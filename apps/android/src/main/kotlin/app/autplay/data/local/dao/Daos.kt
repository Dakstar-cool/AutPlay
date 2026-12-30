package app.autplay.data.local.dao

import app.autplay.data.local.MOMENT_TRACK_REF
import app.autplay.data.local.MomentReleaseListen

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Delete
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Transaction
import androidx.room3.Upsert
import androidx.room3.Update
import app.autplay.data.local.RECENT_WAVE_LISTENS
import app.autplay.data.local.RECOMMENDATION_LISTENS
import app.autplay.data.local.RECOMMENDATION_OUTCOMES
import app.autplay.data.local.RECOMMENDATION_SEQUENCE
import app.autplay.data.local.entity.*
import kotlinx.coroutines.flow.Flow

data class ArtistAppearanceRow(@Embedded val link: CatalogArtistCreditLinkEntity, val plays: Int, val guest: Boolean)

data class TrackListenCount(val trackId: String, val plays: Int)
data class ArtistPlaybackRef(val trackId: String, val mbid: String?, val downloaded: Boolean = false)
data class ArtistPlaybackSource(val trackId: String, val mbid: String?, val downloadId: String?, val fallback: Boolean)
data class HeardCatalogueTrack(val mbid: String?, val trackId: String, val recordingId: String?,
    val title: String?, val artist: String?, val lastPlayedMs: Long)

data class LibraryReleaseRow(@Embedded val release: ReleaseProjectionEntity, val artworkTrackId: String?)
data class EditionCoverTrack(val releaseId: String, val trackRef: String?)
data class LibraryPlaylistRow(@Embedded val playlist: PlaylistEntity, val artworkTrackId: String?)
data class PlaylistOrderRow(val entryId: String, val trackRefId: String, val unavailable: Boolean)
data class PlaylistWaveMember(val playlistId: String, val refId: String)
data class PlaylistServerMember(val playlistId: String, val serverRef: String?)
data class PlaylistAnalysisTitle(val serverId: String, val title: String, val ownerNamed: Boolean, val profile: String)


data class LibraryArtistTrack(val trackId: String, val recordingId: String?, val title: String?, val artist: String?,
    val nameInput: String? = title, val hasTitle: Boolean = false, val hasArtist: Boolean = false,
    val cleanSourceTitle: Boolean = false, val cleanSourceArtist: Boolean = false,
    val projectedSourceTitle: Boolean = false)

data class LibraryBrowseRow(
    val localLibraryEntryId: String?,
    val localUserTrackRefId: String,
    val title: String?,
    val artistName: String?,
    val addedAtMs: Long,
    val availabilityStatus: String,
    val removed: Boolean,
    val serverPlaybackCandidate: Boolean,
    val loved: Boolean = false,
    val onDevice: Boolean = false,
    val nameInput: String? = title, val hasTitle: Boolean = false, val hasArtist: Boolean = false,
    val cleanSourceTitle: Boolean = false, val cleanSourceArtist: Boolean = false,
    val projectedSourceTitle: Boolean = false,
    val serverUserTrackRefId: String? = null,
    val preferenceOnly: Boolean = false,
    val likedAtMs: Long? = null,
    val genre: String? = null,
    val serverProfileId: String,
    val serverRecordingId: String?,
)

// The source of a candidate never changes the owner's recording-level veto.
// Match only the ref itself or a confirmed recording, never a title or a work.
internal const val WAVE_ALLOWED = """
    NOT EXISTS (
        SELECT 1 FROM (
            SELECT u.local_user_track_ref_id AS ref
            UNION ALL
            SELECT sibling.local_user_track_ref_id FROM user_track_ref sibling
                INDEXED BY index_user_track_ref_server_recording_id
            WHERE sibling.server_recording_id = u.server_recording_id
              AND sibling.server_profile_id = :profileId AND sibling.deleted_at_ms IS NULL
            UNION ALL
            SELECT sibling.local_user_track_ref_id FROM user_track_ref sibling
                INDEXED BY index_user_track_ref_local_recording_id
            WHERE sibling.local_recording_id = u.local_recording_id
              AND sibling.server_profile_id = :profileId AND sibling.deleted_at_ms IS NULL
              AND (u.server_recording_id IS NULL OR sibling.server_recording_id IS NULL)
        ) matched CROSS JOIN user_track_preference veto
        WHERE veto.local_user_track_ref_id = matched.ref AND veto.server_profile_id = :profileId
          AND (veto.preference = 'DISLIKED' OR veto.excluded_from_taste = 1)
    )
    AND (u.server_recording_id IS NULL OR u.server_recording_id NOT IN (
        SELECT aggregate_server_id FROM tombstone
        WHERE server_profile_id = :profileId AND aggregate_type = 'RECORDING'
          AND aggregate_server_id IS NOT NULL
    ))
    AND NOT EXISTS (
        SELECT 1 FROM aggregate_redirect redirect
        WHERE redirect.server_profile_id = :profileId AND redirect.aggregate_type = 'RECORDING'
          AND redirect.alias_server_id = u.server_recording_id
    )
"""

// Every personal collection view uses the same three independent reasons for membership.
internal const val LIBRARY_MEMBERSHIP = """
    WITH playlist_saves AS (
        SELECT e.local_user_track_ref_id, MIN(e.added_at_ms) AS added_at_ms
        FROM playlist_entry e JOIN playlist p ON p.local_playlist_id = e.local_playlist_id
            AND p.server_profile_id = e.server_profile_id
        WHERE e.server_profile_id = :profileId AND p.playlist_type = 'MANUAL'
            AND e.removed_at_ms IS NULL AND p.deleted_at_ms IS NULL
        GROUP BY e.local_user_track_ref_id
    ), saved AS (
        SELECT local_user_track_ref_id, added_at_ms FROM library_entry
        WHERE server_profile_id = :profileId AND removed_at_ms IS NULL AND personal_save = 1
        UNION ALL
        SELECT local_user_track_ref_id, updated_at_ms FROM user_track_preference
        WHERE server_profile_id = :profileId AND preference = 'LIKED'
        UNION ALL
        SELECT local_user_track_ref_id, added_at_ms FROM playlist_saves
    ), members AS (
        SELECT local_user_track_ref_id, MIN(added_at_ms) AS added_at_ms FROM saved GROUP BY local_user_track_ref_id
    )
"""

private const val LIBRARY_WAVE_SOURCES = LIBRARY_MEMBERSHIP + """
    , raw_wave_sources AS (
        SELECT u.local_user_track_ref_id AS trackRefId,
               CASE WHEN u.resolution_status = 'RESOLVED' THEN NULLIF(u.server_recording_id, '') END AS recordingId,
               members.added_at_ms AS addedAt,
               (EXISTS (SELECT 1 FROM local_audio_state a WHERE a.local_user_track_ref_id = u.local_user_track_ref_id
                    AND a.status = 'AVAILABLE' AND (a.persisted_uri_permission = 1 OR a.content_uri LIKE 'content://media/%'))
                OR EXISTS (SELECT 1 FROM download_intent d WHERE d.local_user_track_ref_id = u.local_user_track_ref_id
                    AND COALESCE(d.server_profile_id, 'legacy-unscoped') = :profileId AND d.state = 'COMPLETED')
               ) AS localAudio,
               (:vaultAvailable AND u.server_user_track_ref_id IS NOT NULL AND u.server_recording_id IS NOT NULL
                   AND u.resolution_status = 'RESOLVED') AS vaultCandidate
        FROM members JOIN user_track_ref u USING(local_user_track_ref_id)
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND """ + WAVE_ALLOWED + """
    ), wave_sources AS (
        SELECT * FROM (
            SELECT *, ROW_NUMBER() OVER (
                PARTITION BY recordingId, CASE WHEN recordingId IS NULL THEN trackRefId END
                ORDER BY localAudio DESC, vaultCandidate DESC, addedAt DESC, trackRefId
            ) AS recordingRank
            FROM raw_wave_sources WHERE localAudio OR vaultCandidate
        ) WHERE recordingRank = 1
    )
"""

private const val TRACK_LISTENS = """
    (SELECT server_profile_id, local_user_track_ref_id, started_at_ms, 1 AS plays
     FROM listening_event WHERE played_ms > 0
     UNION ALL
     SELECT server_profile_id, local_user_track_ref_id, last_started_at_ms, play_session_count
     FROM listening_track_totals WHERE play_session_count > 0)
"""

@Dao
// Credit owner lookups are keyed by recording. The profile-only index can rescan
// the device's track references for every candidate credit.
interface CatalogProjectionDao {
    @Query("SELECT local_user_track_ref_id AS trackId, sum(plays) AS plays FROM " + TRACK_LISTENS + """
        WHERE server_profile_id = :profileId AND local_user_track_ref_id IN (:trackIds)
        GROUP BY local_user_track_ref_id""")
    suspend fun trackListenCounts(profileId: String, trackIds: List<String>): List<TrackListenCount>

    @Query("""
        SELECT u.local_user_track_ref_id AS trackId, u.server_recording_id AS recordingId,
               COALESCE(NULLIF(trim(u.raw_title), ''), r.title) AS nameInput, json_type(m.payload_json,'$.fields.title') IS NOT NULL AS hasTitle,
               json_type(m.payload_json,'$.fields.artist') IS NOT NULL AS hasArtist,
               CASE WHEN json_extract(m.payload_json,'$.provenance.title.source') IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND coalesce(json_extract(m.payload_json,'$.provenance.title.normalization_version'),'') <> 'display-v9'
                     AND coalesce(json_extract(m.payload_json,'$.provenance.title.locked'),0)=0 THEN 1 ELSE 0 END AS cleanSourceTitle,
               CASE WHEN json_extract(m.payload_json,'$.provenance.title.source') IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND json_extract(m.payload_json,'$.provenance.title.normalization_version') = 'display-v9'
                     AND coalesce(json_extract(m.payload_json,'$.provenance.title.locked'),0)=0 THEN 1 ELSE 0 END AS projectedSourceTitle,
               CASE WHEN json_extract(m.payload_json,'$.provenance.artist.source') IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND coalesce(json_extract(m.payload_json,'$.provenance.artist.normalization_version'),'') <> 'display-v9'
                     AND coalesce(json_extract(m.payload_json,'$.provenance.artist.locked'),0)=0 THEN 1 ELSE 0 END AS cleanSourceArtist,
               CASE WHEN json_type(m.payload_json, '$.fields.title') IS NULL THEN COALESCE(NULLIF(trim(u.raw_title), ''), r.title)
                    ELSE json_extract(m.payload_json, '$.fields.title') END AS title,
               CASE WHEN json_type(m.payload_json, '$.fields.artist') IS NULL THEN COALESCE(NULLIF(trim(u.raw_artist), ''), r.display_artist)
                    ELSE json_extract(m.payload_json, '$.fields.artist') END AS artist
        FROM user_track_ref u
        LEFT JOIN recording_projection r ON r.local_recording_id = u.local_recording_id AND r.is_deleted = 0
        LEFT JOIN track_metadata_projection m ON m.server_profile_id = u.server_profile_id
          AND m.local_user_track_ref_id = u.local_user_track_ref_id
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND u.local_user_track_ref_id IN (:ids)
    """)
    suspend fun libraryArtistTracks(profileId: String, ids: List<String>): List<LibraryArtistTrack>

    @Query(LIBRARY_MEMBERSHIP + """
        SELECT u.local_user_track_ref_id
        FROM user_track_ref u LEFT JOIN members USING (local_user_track_ref_id)
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND (:personal = 0 OR members.local_user_track_ref_id IS NOT NULL)
          AND NOT EXISTS (
            SELECT 1 FROM catalog_artist_credit_link l
            JOIN artist_credit_name_projection n ON n.server_profile_id = l.server_profile_id
                AND n.server_artist_credit_id = l.server_artist_credit_id
            JOIN artist_projection a ON a.server_profile_id = n.server_profile_id
                AND a.server_artist_id = n.server_artist_id AND a.deleted_at_ms IS NULL
            JOIN catalog_artist_credit_link_owner o ON o.server_profile_id = l.server_profile_id
                AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id
                AND o.owner_scope_id = l.owner_scope_id
            JOIN user_track_ref owned INDEXED BY index_user_track_ref_server_recording_id ON owned.server_profile_id = o.server_profile_id
                AND owned.server_recording_id = o.owner_recording_id AND owned.deleted_at_ms IS NULL
            WHERE l.server_profile_id = :profileId AND l.subject_type = 'RECORDING'
              AND l.subject_server_id = u.server_recording_id AND l.owner_scope_complete = 1 AND l.deleted_at_ms IS NULL)
        ORDER BY members.added_at_ms DESC, u.local_user_track_ref_id
    """)
    suspend fun trackIdsWithoutArtistCredit(profileId: String, personal: Boolean): List<String>
    @Query("""SELECT u.* FROM user_track_ref u
        WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL AND EXISTS (
          SELECT 1 FROM catalog_artist_credit_link l JOIN artist_credit_name_projection n
            ON n.server_profile_id=l.server_profile_id AND n.server_artist_credit_id=l.server_artist_credit_id
          JOIN artist_projection a ON a.server_profile_id=n.server_profile_id AND a.server_artist_id=n.server_artist_id
          JOIN artist_credit_projection c ON c.server_profile_id=l.server_profile_id
            AND c.server_artist_credit_id=l.server_artist_credit_id AND c.deleted_at_ms IS NULL
          JOIN catalog_artist_credit_link_owner o ON o.server_profile_id=l.server_profile_id
            AND o.subject_type=l.subject_type AND o.subject_server_id=l.subject_server_id AND o.owner_scope_id=l.owner_scope_id
          WHERE l.server_profile_id=u.server_profile_id AND l.subject_type='RECORDING' AND l.owner_scope_complete=1
            AND l.deleted_at_ms IS NULL AND a.deleted_at_ms IS NULL AND l.subject_server_id=u.server_recording_id
            AND o.owner_recording_id=u.server_recording_id
            AND ((' ' || a.name) GLOB :pattern OR (' ' || n.credited_name) GLOB :pattern
              OR (a.identity_status='ACTIVE' AND n.server_artist_id IN (
                  SELECT other.server_artist_id FROM artist_credit_name_projection other
                  JOIN artist_credit_projection credit ON credit.server_profile_id=other.server_profile_id
                    AND credit.server_artist_credit_id=other.server_artist_credit_id AND credit.deleted_at_ms IS NULL
                  WHERE other.server_profile_id=:profile AND (' ' || other.credited_name) GLOB :pattern
                    AND EXISTS (SELECT 1 FROM catalog_artist_credit_link link
                      CROSS JOIN catalog_artist_credit_link_owner owner ON owner.server_profile_id=link.server_profile_id
                        AND owner.subject_type=link.subject_type AND owner.subject_server_id=link.subject_server_id
                        AND owner.owner_scope_id=link.owner_scope_id
                      JOIN user_track_ref owned INDEXED BY index_user_track_ref_server_recording_id
                        ON owned.server_profile_id=owner.server_profile_id AND owned.server_recording_id=owner.owner_recording_id
                      WHERE link.server_profile_id=other.server_profile_id AND link.server_artist_credit_id=other.server_artist_credit_id
                        AND link.owner_scope_complete=1 AND link.deleted_at_ms IS NULL AND owned.deleted_at_ms IS NULL)))))
          AND u.local_user_track_ref_id=(SELECT c.local_user_track_ref_id FROM user_track_ref c INDEXED BY index_user_track_ref_server_recording_id
            WHERE c.server_profile_id=u.server_profile_id AND c.server_recording_id=u.server_recording_id AND c.deleted_at_ms IS NULL
            ORDER BY c.server_user_track_ref_id IS NULL, c.server_user_track_ref_id, c.created_at_ms, c.local_user_track_ref_id LIMIT 1)
        ORDER BY u.raw_title COLLATE NOCASE, u.server_recording_id LIMIT :limit""")
    suspend fun tracksForArtistName(profile: String, pattern: String, limit: Int): List<UserTrackRefEntity>

    @Query("UPDATE catalog_page SET observedAtMs=0 WHERE profile=:profile AND substr(pageKey,1,length(:prefix))=:prefix")
    suspend fun expireVaultPages(profile: String, prefix: String)
    @Query("SELECT observedAtMs FROM catalog_page WHERE profile=:profile AND pageKey=:key")
    fun catalogPageTimestamp(profile: String, key: String): kotlinx.coroutines.flow.Flow<Long?>

    @Query("""SELECT (SELECT count(*) || ':' || coalesce(max(updated_at_ms),0) FROM user_track_ref
        WHERE server_profile_id=:profile AND deleted_at_ms IS NULL) || ':' ||
        (SELECT count(*) || ':' || coalesce(max(updated_at_ms),0) FROM track_metadata_projection
        WHERE server_profile_id=:profile)""")
    fun observeAlbumLibraryRevision(profile: String): kotlinx.coroutines.flow.Flow<String>

    @Query("DELETE FROM catalog_page WHERE profile=:profile AND pageKey=:key")
    suspend fun deleteCatalogPage(profile: String, key: String)

    @Query("""DELETE FROM catalog_page WHERE profile=:profile AND pageKey=:key
        AND observedAtMs=:observedAt AND document=:document""")
    suspend fun discardUnchangedCatalogPage(profile: String, key: String, observedAt: Long, document: String)

    @Upsert suspend fun putCatalogPage(row: CatalogPage)
    @Query("SELECT * FROM catalog_page WHERE profile=:profile AND pageKey=:key")
    suspend fun catalogPage(profile: String, key: String): CatalogPage?
    @Query("""DELETE FROM catalog_page WHERE profile=:profile AND pageKey IN (
        SELECT pageKey FROM (
            SELECT pageKey, row_number() OVER (
                PARTITION BY (pageKey LIKE '%:tracklist:%')
                ORDER BY observedAtMs DESC, pageKey
            ) AS position
            FROM catalog_page WHERE profile=:profile
        )
        WHERE position > CASE WHEN pageKey LIKE '%:tracklist:%' THEN 2048 ELSE 256 END
    )""")
    suspend fun trimCatalogPages(profile: String)

    @Query("""SELECT DISTINCT e.* FROM catalog_edition_track e JOIN user_track_ref u ON u.server_profile_id=e.profile
        AND u.server_recording_id=e.recordingId AND u.deleted_at_ms IS NULL
        WHERE e.profile=:profile AND e.deleted=0 AND u.local_user_track_ref_id IN (:tracks)""")
    suspend fun editionsForTracks(profile: String, tracks: List<String>): List<CatalogEditionTrack>


    @Query("""SELECT ids.releaseId, (
        SELECT u.local_user_track_ref_id FROM catalog_edition_track e JOIN user_track_ref u
            ON u.server_profile_id=e.profile AND u.server_recording_id=e.recordingId
        LEFT JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)
        WHERE e.profile=:profile AND e.releaseId=ids.releaseId AND e.deleted=0 AND u.deleted_at_ms IS NULL
        ORDER BY m.artwork_sha256 IS NULL,e.disc,e.position,e.trackId,u.server_user_track_ref_id IS NULL,u.server_user_track_ref_id,
            u.created_at_ms,u.local_user_track_ref_id LIMIT 1) AS trackRef
        FROM (SELECT DISTINCT releaseId FROM catalog_edition_track WHERE profile=:profile AND releaseId IN (:ids)) ids""")
    suspend fun coverTracksForEditions(profile: String, ids: List<String>): List<EditionCoverTrack>

    @Upsert suspend fun putEditionTrack(track: CatalogEditionTrack)
    @Query("SELECT * FROM catalog_edition_track WHERE profile=:profile AND trackId=:id")
    suspend fun editionPosition(profile: String, id: String): CatalogEditionTrack?
    @Query("""SELECT e.* FROM catalog_edition_track e WHERE profile=:profile AND releaseId IN (:ids) AND deleted=0
        AND EXISTS (SELECT 1 FROM user_track_ref u WHERE u.server_profile_id=e.profile
                    AND u.server_recording_id=e.recordingId AND u.deleted_at_ms IS NULL)
        ORDER BY releaseId, disc, position, trackId""")
    suspend fun editionTracks(profile: String, ids: List<String>): List<CatalogEditionTrack>

    @Query(LIBRARY_MEMBERSHIP + """SELECT e.* FROM catalog_edition_track e WHERE profile=:profileId AND deleted=0
        AND EXISTS (SELECT 1 FROM user_track_ref u JOIN members USING(local_user_track_ref_id)
                    WHERE u.server_profile_id=e.profile AND u.server_recording_id=e.recordingId AND u.deleted_at_ms IS NULL)
        ORDER BY releaseId, disc, position, trackId""")
    fun libraryEditionTracks(profileId: String): Flow<List<CatalogEditionTrack>>

    @Query(HOME_VAULT_RELEASES)
    fun homeVaultReleases(profile: String, mbids: List<String>): Flow<List<HomeVaultReleaseRow>>

    @Upsert suspend fun upsertRecordings(rows: List<RecordingProjectionEntity>)
    @Upsert suspend fun upsertReleases(rows: List<ReleaseProjectionEntity>)
    @Upsert suspend fun upsertReleaseTracks(rows: List<ReleaseTrackProjectionEntity>)
    @Query("SELECT * FROM recording_projection WHERE local_recording_id = :localId") suspend fun recording(localId: String): RecordingProjectionEntity?
    @Query("SELECT * FROM recording_projection WHERE local_recording_id IN (:localIds) AND is_deleted = 0 LIMIT :limit") suspend fun recordings(localIds: List<String>, limit: Int): List<RecordingProjectionEntity>
    @Query("SELECT * FROM recording_projection WHERE server_recording_id IN (:serverIds) AND is_deleted = 0 LIMIT :limit") suspend fun recordingsByServerIds(serverIds: List<String>, limit: Int): List<RecordingProjectionEntity>
    @Query("SELECT * FROM release_projection WHERE local_release_id = :localId AND is_deleted = 0") suspend fun release(localId: String): ReleaseProjectionEntity?
    @Query("SELECT DISTINCT rel.* FROM release_projection rel JOIN release_track_projection rt ON rt.local_release_id = rel.local_release_id JOIN user_track_ref u ON u.local_recording_id = rt.local_recording_id WHERE rel.server_release_id IN (:serverIds) AND rel.is_deleted = 0 AND u.deleted_at_ms IS NULL AND u.server_profile_id = :profileId ORDER BY rel.projection_updated_at_ms DESC, rel.local_release_id ASC LIMIT :limit") suspend fun releasesByServerIdsForProfile(profileId: String, serverIds: List<String>, limit: Int): List<ReleaseProjectionEntity>
    @Query("SELECT DISTINCT rel.* FROM release_projection rel JOIN release_track_projection rt ON rt.local_release_id = rel.local_release_id JOIN user_track_ref u ON u.local_recording_id = rt.local_recording_id WHERE rel.local_release_id = :localId AND rel.is_deleted = 0 AND u.deleted_at_ms IS NULL AND u.server_profile_id = :profileId LIMIT 1") suspend fun releaseForProfile(localId: String, profileId: String): ReleaseProjectionEntity?
    @Query(LIBRARY_MEMBERSHIP + """
        SELECT rel.*, (SELECT ref.local_user_track_ref_id FROM release_track_projection pos
            JOIN user_track_ref ref ON ref.local_recording_id=pos.local_recording_id
            LEFT JOIN track_metadata_projection m ON m.server_profile_id=ref.server_profile_id AND m.local_user_track_ref_id=ref.local_user_track_ref_id
            WHERE pos.local_release_id=rel.local_release_id AND ref.server_profile_id=:profileId AND ref.deleted_at_ms IS NULL
            ORDER BY m.artwork_sha256 IS NULL,pos.medium_position,pos.sequence_no,pos.local_release_track_id,ref.server_user_track_ref_id IS NULL,
                ref.server_user_track_ref_id,ref.created_at_ms,ref.local_user_track_ref_id LIMIT 1) AS artworkTrackId
        FROM release_projection rel
        JOIN release_track_projection rt ON rt.local_release_id = rel.local_release_id
        JOIN user_track_ref u ON u.local_recording_id = rt.local_recording_id
        JOIN members ON members.local_user_track_ref_id = u.local_user_track_ref_id
        WHERE rel.is_deleted = 0 AND u.deleted_at_ms IS NULL AND u.server_profile_id = :profileId
        GROUP BY rel.local_release_id
        ORDER BY rel.release_date_text DESC, rel.title COLLATE NOCASE, rel.local_release_id ASC LIMIT :limit
    """)
    fun releasesForProfile(profileId: String, limit: Int): Flow<List<LibraryReleaseRow>>
    @Query("SELECT * FROM release_track_projection WHERE local_release_id = :localReleaseId ORDER BY medium_position ASC, sequence_no ASC, local_release_track_id ASC LIMIT :limit") suspend fun releaseTracks(localReleaseId: String, limit: Int): List<ReleaseTrackProjectionEntity>
    @Query("""
        SELECT DISTINCT rel.* FROM user_track_ref u
        JOIN release_track_projection rt ON rt.local_recording_id = u.local_recording_id
        JOIN release_projection rel ON rel.local_release_id = rt.local_release_id AND rel.is_deleted = 0
        WHERE u.local_user_track_ref_id = :trackRefId AND u.server_profile_id = :profile AND u.deleted_at_ms IS NULL
        ORDER BY rel.local_release_id
    """)
    suspend fun releasesForTrack(profile: String, trackRefId: String): List<ReleaseProjectionEntity>

    @Query("""
        SELECT a.* FROM user_track_ref playing
        JOIN catalog_artist_credit_link l ON l.server_profile_id = playing.server_profile_id
            AND l.subject_type = 'RECORDING' AND l.subject_server_id = playing.server_recording_id
        JOIN artist_credit_projection c ON c.server_profile_id = l.server_profile_id
            AND c.server_artist_credit_id = l.server_artist_credit_id AND c.deleted_at_ms IS NULL
        JOIN artist_credit_name_projection n ON n.server_profile_id = c.server_profile_id
            AND n.server_artist_credit_id = c.server_artist_credit_id
        JOIN artist_projection a ON a.server_profile_id = n.server_profile_id AND a.server_artist_id = n.server_artist_id
        WHERE playing.server_profile_id = :profile AND playing.local_user_track_ref_id = :trackId
          AND playing.deleted_at_ms IS NULL AND a.deleted_at_ms IS NULL
          AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (
            SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref owned INDEXED BY index_user_track_ref_server_recording_id
                ON owned.server_profile_id = o.server_profile_id AND owned.server_recording_id = o.owner_recording_id
            WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type
              AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id
              AND owned.deleted_at_ms IS NULL)
        GROUP BY a.local_artist_id ORDER BY MIN(n.position), a.server_artist_id
    """)
    fun observeTrackArtists(profile: String, trackId: String): Flow<List<ArtistProjectionEntity>>

    @Upsert suspend fun upsertArtists(rows: List<ArtistProjectionEntity>)
    @Upsert suspend fun upsertArtistCredits(rows: List<ArtistCreditProjectionEntity>)
    @Upsert suspend fun upsertArtistCreditNames(rows: List<ArtistCreditNameProjectionEntity>)
    @Upsert suspend fun upsertArtistCreditLinks(rows: List<CatalogArtistCreditLinkEntity>)
    @Upsert suspend fun upsertArtistCreditLinkOwners(rows: List<CatalogArtistCreditLinkOwnerEntity>)
    @Query("DELETE FROM catalog_artist_credit_link_owner WHERE server_profile_id = :profileId AND subject_type = :subjectType AND subject_server_id = :subjectId") suspend fun deleteArtistCreditLinkOwners(profileId: String, subjectType: String, subjectId: String)
    @Query("DELETE FROM artist_credit_name_projection WHERE server_profile_id = :profileId AND server_artist_credit_id = :creditId") suspend fun deleteArtistCreditNames(profileId: String, creditId: String)
    @Query("SELECT * FROM artist_credit_name_projection WHERE server_profile_id = :profileId AND server_artist_credit_id = :creditId ORDER BY position ASC LIMIT :limit") suspend fun namesForCredit(profileId: String, creditId: String, limit: Int): List<ArtistCreditNameProjectionEntity>
    @Query("SELECT n.* FROM artist_credit_name_projection n WHERE n.server_profile_id = :profileId AND n.server_artist_credit_id IN (:creditIds) AND (SELECT count(*) FROM artist_credit_name_projection earlier WHERE earlier.server_profile_id = n.server_profile_id AND earlier.server_artist_credit_id = n.server_artist_credit_id AND earlier.position <= n.position) <= :memberLimit ORDER BY n.server_artist_credit_id, n.position") suspend fun namesForCredits(profileId: String, creditIds: List<String>, memberLimit: Int): List<ArtistCreditNameProjectionEntity>
    @Query("SELECT * FROM artist_projection WHERE server_profile_id = :profileId AND server_artist_id = :artistId LIMIT 1") suspend fun artist(profileId: String, artistId: String): ArtistProjectionEntity?
    @Query("SELECT * FROM artist_credit_projection WHERE server_profile_id = :profileId AND server_artist_credit_id = :creditId LIMIT 1") suspend fun artistCredit(profileId: String, creditId: String): ArtistCreditProjectionEntity?
    @Query("SELECT * FROM catalog_artist_credit_link WHERE server_profile_id = :profileId AND subject_type = :subjectType AND subject_server_id = :subjectId LIMIT 1") suspend fun artistCreditLink(profileId: String, subjectType: String, subjectId: String): CatalogArtistCreditLinkEntity?
    @Query("SELECT DISTINCT a.* FROM artist_projection a JOIN artist_credit_name_projection n ON n.server_profile_id = a.server_profile_id AND n.server_artist_id = a.server_artist_id JOIN catalog_artist_credit_link l ON l.server_profile_id = n.server_profile_id AND l.server_artist_credit_id = n.server_artist_credit_id WHERE a.server_profile_id = :profileId AND a.deleted_at_ms IS NULL AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) ORDER BY COALESCE(a.sort_name, a.name), a.server_artist_id LIMIT :limit") suspend fun ownedArtists(profileId: String, limit: Int): List<ArtistProjectionEntity>
    @Query("SELECT DISTINCT a.* FROM artist_projection a JOIN artist_credit_name_projection n ON n.server_profile_id = a.server_profile_id AND n.server_artist_id = a.server_artist_id JOIN catalog_artist_credit_link l ON l.server_profile_id = n.server_profile_id AND l.server_artist_credit_id = n.server_artist_credit_id WHERE a.server_profile_id = :profileId AND a.deleted_at_ms IS NULL AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) ORDER BY COALESCE(a.sort_name, a.name), a.server_artist_id LIMIT :limit") fun observeAccessibleArtists(profileId: String, limit: Int): Flow<List<ArtistProjectionEntity>>
    @Query(LIBRARY_MEMBERSHIP + "SELECT DISTINCT a.* FROM artist_projection a JOIN artist_credit_name_projection n ON n.server_profile_id = a.server_profile_id AND n.server_artist_id = a.server_artist_id JOIN catalog_artist_credit_link l ON l.server_profile_id = n.server_profile_id AND l.server_artist_credit_id = n.server_artist_credit_id WHERE a.server_profile_id = :profileId AND a.deleted_at_ms IS NULL AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL JOIN members ON members.local_user_track_ref_id = u.local_user_track_ref_id WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) ORDER BY COALESCE(a.sort_name, a.name), a.server_artist_id LIMIT :limit") fun observeOwnedArtists(profileId: String, limit: Int): Flow<List<ArtistProjectionEntity>>
    @Query("SELECT DISTINCT a.* FROM artist_projection a JOIN artist_credit_name_projection n ON n.server_profile_id = a.server_profile_id AND n.server_artist_id = a.server_artist_id JOIN catalog_artist_credit_link l ON l.server_profile_id = n.server_profile_id AND l.server_artist_credit_id = n.server_artist_credit_id WHERE a.server_profile_id = :profileId AND a.server_artist_id = :artistId AND a.deleted_at_ms IS NULL AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) LIMIT 1") suspend fun ownedArtist(profileId: String, artistId: String): ArtistProjectionEntity?
    @Query("SELECT DISTINCT c.* FROM artist_credit_projection c JOIN artist_credit_name_projection n ON n.server_profile_id = c.server_profile_id AND n.server_artist_credit_id = c.server_artist_credit_id JOIN catalog_artist_credit_link l ON l.server_profile_id = c.server_profile_id AND l.server_artist_credit_id = c.server_artist_credit_id WHERE c.server_profile_id = :profileId AND n.server_artist_id IN (:artistIds) AND c.deleted_at_ms IS NULL AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) ORDER BY c.server_artist_credit_id LIMIT :limit") suspend fun ownedCreditsForArtist(profileId: String, artistIds: List<String>, limit: Int): List<ArtistCreditProjectionEntity>
    @Query("SELECT DISTINCT c.* FROM artist_credit_projection c JOIN catalog_artist_credit_link l ON l.server_profile_id = c.server_profile_id AND l.server_artist_credit_id = c.server_artist_credit_id WHERE c.server_profile_id = :profileId AND c.server_artist_credit_id = :creditId AND c.deleted_at_ms IS NULL AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) LIMIT 1") suspend fun ownedArtistCredit(profileId: String, creditId: String): ArtistCreditProjectionEntity?
    @Query("SELECT l.* FROM catalog_artist_credit_link l WHERE l.server_profile_id = :profileId AND l.subject_type = :subjectType AND l.subject_server_id = :subjectId AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id AND u.deleted_at_ms IS NULL WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id) LIMIT :limit") suspend fun creditLinksForSubject(profileId: String, subjectType: String, subjectId: String, limit: Int): List<CatalogArtistCreditLinkEntity>
    @Query(LIBRARY_MEMBERSHIP + """, owned AS (
            SELECT DISTINCT l.local_catalog_artist_credit_link_id AS linkId, l.subject_type AS kind,
                l.subject_server_id AS subjectId
            FROM catalog_artist_credit_link l JOIN artist_credit_name_projection n
              ON n.server_profile_id = l.server_profile_id AND n.server_artist_credit_id = l.server_artist_credit_id
            WHERE l.server_profile_id = :profileId AND n.server_artist_id IN (:artistIds)
              AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND EXISTS (
                SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id
                  ON u.server_profile_id = o.server_profile_id AND u.server_recording_id = o.owner_recording_id
                WHERE (:personal = 0 OR u.local_user_track_ref_id IN (SELECT local_user_track_ref_id FROM members))
                  AND o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type
                  AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id
                  AND u.deleted_at_ms IS NULL)
        ), counted AS (
            SELECT owned.*, CASE WHEN kind = 'RECORDING' THEN (
                SELECT coalesce(sum(e.plays), 0) FROM user_track_ref u INDEXED BY index_user_track_ref_server_recording_id JOIN """ + TRACK_LISTENS + """ e
                  ON e.local_user_track_ref_id = u.local_user_track_ref_id
                WHERE u.server_profile_id = :profileId AND u.server_recording_id = owned.subjectId
                  AND e.server_profile_id = :profileId
            ) ELSE 0 END AS plays FROM owned
        ), ranked AS (
            SELECT counted.*, ROW_NUMBER() OVER (PARTITION BY kind ORDER BY plays DESC, subjectId) AS sectionPosition
            FROM counted
        )
        SELECT l.*, ranked.plays, NOT EXISTS (SELECT 1 FROM artist_credit_name_projection n
            WHERE n.server_profile_id=:profileId AND n.server_artist_credit_id=l.server_artist_credit_id
              AND n.server_artist_id IN (:artistIds) AND upper(n.role) NOT IN ('GUEST','FEATURED','FEATURING'))
            AS guest FROM ranked JOIN catalog_artist_credit_link l
          ON l.local_catalog_artist_credit_link_id = ranked.linkId
        ORDER BY ranked.sectionPosition, ranked.kind, ranked.subjectId LIMIT :limit OFFSET :offset
    """)
    suspend fun ownedSubjectLinksForArtist(profileId: String, artistIds: List<String>, limit: Int, personal: Boolean, offset: Int = 0): List<ArtistAppearanceRow>
}

data class WaveListen(val refId: String, val startedAtMs: Long, val playedMs: Long, val origin: String)

@Dao
interface LibraryDao {
    @Upsert suspend fun setWaveQuestion(question: WaveQuestionEntity)

    @Query("SELECT * FROM wave_question WHERE server_profile_id = :profileId")
    suspend fun waveQuestion(profileId: String): WaveQuestionEntity?

    @Query("DELETE FROM wave_question WHERE server_profile_id = :profileId")
    suspend fun clearWaveQuestion(profileId: String)

    @Upsert suspend fun setWaveQuestionDisplay(display: WaveQuestionDisplayEntity)

    @Query("SELECT * FROM wave_question_display WHERE server_profile_id = :profileId")
    suspend fun waveQuestionDisplay(profileId: String): WaveQuestionDisplayEntity?

    @Query("DELETE FROM wave_question_display WHERE server_profile_id = :profileId")
    suspend fun clearWaveQuestionDisplay(profileId: String)

    @Query("""SELECT u.* FROM user_track_ref u WHERE u.server_profile_id = :profileId
        AND u.local_user_track_ref_id IN (:ids) AND u.deleted_at_ms IS NULL AND """ + WAVE_ALLOWED)
    suspend fun questionTracks(profileId: String, ids: List<String>): List<UserTrackRefEntity>

    @Query("""SELECT * FROM wave_suitability WHERE server_profile_id=:profile
        AND local_user_track_ref_id=:ref AND theme=:theme""")
    suspend fun waveAnswer(profile: String, ref: String, theme: String): WaveSuitabilityEntity?

    // The target has already passed questionTracks. Match the live origin just as waveSuitability does.
    @Query("""SELECT EXISTS(
        SELECT 1 FROM wave_suitability a
        JOIN user_track_ref origin ON origin.local_user_track_ref_id = a.local_user_track_ref_id
            AND origin.server_profile_id = a.server_profile_id AND origin.deleted_at_ms IS NULL
        WHERE a.server_profile_id = :profile AND a.theme = :theme AND a.local_user_track_ref_id <> :ref
          AND a.recording_key = :recordingKey
          AND a.recording_key = coalesce('s:' || origin.server_recording_id,
              'l:' || origin.local_recording_id, 'r:' || origin.local_user_track_ref_id)
    )""")
    suspend fun hasOtherWaveAnswer(profile: String, ref: String, theme: String, recordingKey: String): Boolean

    @Upsert suspend fun setWaveSuitability(answer: WaveSuitabilityEntity)

    @Query("DELETE FROM wave_suitability WHERE server_profile_id=:profile AND local_user_track_ref_id=:ref AND theme=:theme")
    suspend fun clearWaveSuitability(profile: String, ref: String, theme: String)

    // Reuse a pilot answer for aliases of the same recording only while the original still matches.
    // Pre-31 decisions have no recording key and keep their original, reference-local scope.
    @Query("""SELECT a.server_profile_id, u.local_user_track_ref_id, a.theme, a.choice, a.recording_key,
            a.event_id, a.answered_at_ms, a.shown_at_ms, a.algorithm_version, a.queue_position
        FROM wave_suitability a
        JOIN user_track_ref origin ON origin.local_user_track_ref_id = a.local_user_track_ref_id
            AND origin.server_profile_id = a.server_profile_id AND origin.deleted_at_ms IS NULL
        JOIN user_track_ref u ON u.local_user_track_ref_id IN (
            SELECT a.local_user_track_ref_id
            UNION ALL
            SELECT sibling.local_user_track_ref_id FROM user_track_ref sibling
                INDEXED BY index_user_track_ref_server_recording_id
            WHERE a.recording_key IS NOT NULL AND sibling.server_recording_id = origin.server_recording_id
                AND sibling.server_profile_id = :profileId
            UNION ALL
            SELECT sibling.local_user_track_ref_id FROM user_track_ref sibling
                INDEXED BY index_user_track_ref_local_recording_id
            WHERE a.recording_key IS NOT NULL AND origin.server_recording_id IS NULL
                AND sibling.server_recording_id IS NULL AND sibling.local_recording_id = origin.local_recording_id
                AND sibling.server_profile_id = :profileId
        )
        WHERE a.server_profile_id=:profileId AND u.deleted_at_ms IS NULL
          AND (a.recording_key IS NULL OR a.recording_key = coalesce('s:' || origin.server_recording_id,
              'l:' || origin.local_recording_id, 'r:' || origin.local_user_track_ref_id)) AND """ + WAVE_ALLOWED)
    suspend fun waveSuitability(profileId: String): List<WaveSuitabilityEntity>

    @Query("""
        SELECT refId, started_at_ms AS startedAtMs, playedMs, origin FROM (
            SELECT local_user_track_ref_id AS refId, started_at_ms, played_ms AS playedMs, event_origin AS origin, listening_event_id
            FROM """ + RECENT_WAVE_LISTENS + """
            WHERE server_profile_id = :profile AND started_at_ms > :since AND started_at_ms <= :now
            UNION ALL
            SELECT e.local_user_track_ref_id, s.active_session_started_at_ms, s.active_session_observed_played_ms,
                   CASE WHEN e.source_origin = 'LIBRARY' THEN 'ORGANIC' ELSE e.source_origin END, s.active_listening_event_id
            FROM queue_snapshot s JOIN queue_entry e ON e.queue_snapshot_id = s.queue_snapshot_id AND e.queue_entry_id = s.current_entry_id
            WHERE s.is_active = 1 AND COALESCE(s.server_profile_id, 'legacy-unscoped') = :profile
              AND s.active_listening_event_id IS NOT NULL AND s.active_session_observed_played_ms > 0
              AND s.session_excluded_from_taste = 0 AND s.active_listen_excluded_from_taste = 0
              AND s.active_session_started_at_ms > :since AND s.active_session_started_at_ms <= :now
        )
        ORDER BY started_at_ms, listening_event_id
    """)
    suspend fun recentWaveListens(profile: String, since: Long, now: Long): List<WaveListen>

    /** Likes and active manual playlists remain visible beyond the window of recent saves. */
    @Query(LIBRARY_MEMBERSHIP + """, recent AS (
            SELECT local_user_track_ref_id FROM library_entry
            WHERE server_profile_id = :profileId AND removed_at_ms IS NULL AND personal_save = 1
            ORDER BY added_at_ms DESC, local_user_track_ref_id LIMIT :limit
        ), browse_members AS (
            SELECT local_user_track_ref_id, added_at_ms FROM members WHERE NOT :removed
            UNION ALL
            SELECT local_user_track_ref_id, removed_at_ms FROM library_entry
            WHERE :removed AND server_profile_id = :profileId AND removed_at_ms IS NOT NULL AND personal_save = 1
        )
        SELECT l.local_library_entry_id AS localLibraryEntryId,
               u.local_user_track_ref_id AS localUserTrackRefId, u.raw_title AS nameInput,
               u.server_user_track_ref_id AS serverUserTrackRefId,
               u.server_profile_id AS serverProfileId,
               CASE WHEN u.resolution_status = 'RESOLVED' THEN NULLIF(u.server_recording_id, '') END AS serverRecordingId,
               json_type(m.payload_json,'$.fields.title') IS NOT NULL AS hasTitle,
               json_type(m.payload_json,'$.fields.artist') IS NOT NULL AS hasArtist,
               CASE WHEN json_extract(m.payload_json,'$.provenance.title.source') IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND coalesce(json_extract(m.payload_json,'$.provenance.title.normalization_version'),'') <> 'display-v9'
                     AND coalesce(json_extract(m.payload_json,'$.provenance.title.locked'),0)=0 THEN 1 ELSE 0 END AS cleanSourceTitle,
               CASE WHEN json_extract(m.payload_json,'$.provenance.title.source') IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND json_extract(m.payload_json,'$.provenance.title.normalization_version') = 'display-v9'
                     AND coalesce(json_extract(m.payload_json,'$.provenance.title.locked'),0)=0 THEN 1 ELSE 0 END AS projectedSourceTitle,
               CASE WHEN json_extract(m.payload_json,'$.provenance.artist.source') IN ('EMBEDDED','SOURCE_NATIVE','FILENAME','SOURCE_LABEL')
                     AND coalesce(json_extract(m.payload_json,'$.provenance.artist.normalization_version'),'') <> 'display-v9'
                     AND coalesce(json_extract(m.payload_json,'$.provenance.artist.locked'),0)=0 THEN 1 ELSE 0 END AS cleanSourceArtist,
               CASE WHEN json_type(m.payload_json, '$.fields.title') IS NULL THEN u.raw_title
                    ELSE json_extract(m.payload_json, '$.fields.title') END AS title,
               CASE WHEN json_type(m.payload_json, '$.fields.artist') IS NULL THEN u.raw_artist
                    ELSE json_extract(m.payload_json, '$.fields.artist') END AS artistName,
               CASE WHEN :removed THEN l.removed_at_ms ELSE COALESCE(l.added_at_ms, members.added_at_ms) END AS addedAtMs,
               COALESCE(l.availability_status, 'PENDING') AS availabilityStatus,
               :removed AS removed,
               (u.server_user_track_ref_id IS NOT NULL AND u.server_recording_id IS NOT NULL
                    AND u.resolution_status = 'RESOLVED') AS serverPlaybackCandidate,
               COALESCE(p.preference = 'LIKED', 0) AS loved,
               CASE WHEN p.preference = 'LIKED' THEN p.liked_at_ms END AS likedAtMs,
               CASE WHEN p.preference = 'LIKED' AND json_array_length(m.payload_json, '$.fields.genres') BETWEEN 1 AND 12
                    THEN (SELECT trim(tag.value) FROM json_each(m.payload_json, '$.fields.genres') AS tag
                          WHERE tag.type = 'text' AND length(trim(tag.value)) BETWEEN 1 AND 100
                          LIMIT 1) END AS genre,
               (COALESCE(p.preference = 'LIKED', 0) AND u.server_recording_id IS NULL
                    AND l.local_library_entry_id IS NULL
                    AND u.local_user_track_ref_id NOT IN (SELECT local_user_track_ref_id FROM playlist_saves)
                    AND NOT EXISTS (SELECT 1 FROM local_audio_state source_audio
                        WHERE source_audio.local_user_track_ref_id=u.local_user_track_ref_id)) AS preferenceOnly,
               (EXISTS (SELECT 1 FROM local_audio_state a
                        WHERE a.local_user_track_ref_id = u.local_user_track_ref_id
                          AND a.storage_class = 'USER_IMPORT' AND a.status = 'AVAILABLE'
                          AND (a.persisted_uri_permission = 1 OR a.content_uri LIKE 'content://media/%'))
                OR EXISTS (SELECT 1 FROM download_intent d
                           WHERE d.local_user_track_ref_id = u.local_user_track_ref_id
                             AND COALESCE(d.server_profile_id, 'legacy-unscoped') = :profileId
                             AND d.state = 'COMPLETED')) AS onDevice
        FROM browse_members members JOIN user_track_ref u USING (local_user_track_ref_id)
        LEFT JOIN library_entry l ON l.local_user_track_ref_id = u.local_user_track_ref_id AND l.server_profile_id = :profileId
            AND (l.removed_at_ms IS NOT NULL) = :removed AND l.personal_save = 1
        LEFT JOIN user_track_preference p ON p.local_user_track_ref_id = u.local_user_track_ref_id AND p.server_profile_id = :profileId
        LEFT JOIN track_metadata_projection m ON m.local_user_track_ref_id = u.local_user_track_ref_id AND m.server_profile_id = :profileId
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND (:removed OR :limit < 0 OR u.local_user_track_ref_id IN (SELECT local_user_track_ref_id FROM recent)
               OR p.preference = 'LIKED' OR u.local_user_track_ref_id IN (SELECT local_user_track_ref_id FROM playlist_saves))
        ORDER BY addedAtMs DESC, localUserTrackRefId
    """)
    fun browseLibrary(profileId: String, limit: Int, removed: Boolean = false): Flow<List<LibraryBrowseRow>>

    @Query(LIBRARY_MEMBERSHIP + """
        , playable_sources AS (
            SELECT u.local_user_track_ref_id AS id, members.added_at_ms AS added,
                   CASE WHEN u.resolution_status='RESOLVED' THEN nullif(u.server_recording_id,'') END AS recording,
                   (:server AND u.server_user_track_ref_id IS NOT NULL AND u.server_recording_id IS NOT NULL
                       AND u.resolution_status='RESOLVED') AS vault,
                   (EXISTS (SELECT 1 FROM local_audio_state a WHERE a.local_user_track_ref_id=u.local_user_track_ref_id
                       AND a.status='AVAILABLE' AND (a.storage_class!='USER_IMPORT' OR a.persisted_uri_permission=1 OR a.content_uri LIKE 'content://media/%'))
                    OR EXISTS (SELECT 1 FROM download_intent d WHERE d.local_user_track_ref_id = u.local_user_track_ref_id
                       AND COALESCE(d.server_profile_id,'legacy-unscoped')=:profileId
                       AND d.state='COMPLETED' AND d.media3_download_id IS NOT NULL)) AS offline
            FROM members JOIN user_track_ref u USING(local_user_track_ref_id)
            WHERE u.deleted_at_ms IS NULL AND u.server_profile_id=:profileId
        ), playable AS (
            SELECT *, ROW_NUMBER() OVER (
                PARTITION BY recording, CASE WHEN recording IS NULL THEN id END
                ORDER BY offline DESC, vault DESC, added DESC, id
            ) AS recordingRank
            FROM playable_sources WHERE offline OR vault
        )
        SELECT p.id FROM playable p LEFT JOIN playable anchor ON anchor.id=:trackId
        WHERE p.recordingRank = 1 AND p.id<>:trackId AND (p.recording IS NULL OR p.recording IS NOT (
            SELECT server_recording_id FROM user_track_ref WHERE local_user_track_ref_id=:trackId
            AND server_profile_id=:profileId AND resolution_status='RESOLVED'
        )) ORDER BY CASE WHEN anchor.id IS NULL OR p.added<anchor.added
            OR (p.added=anchor.added AND p.id>anchor.id) THEN 0 ELSE 1 END, p.added DESC, p.id LIMIT 200
    """)
    suspend fun nextPlayableLibraryTracks(profileId: String, trackId: String, server: Boolean): List<String>

    @Query(LIBRARY_WAVE_SOURCES + """
        , ranked_wave_sources AS (
            SELECT trackRefId, localAudio, ROW_NUMBER() OVER (PARTITION BY localAudio ORDER BY RANDOM()) AS sourceRank
            FROM wave_sources
            WHERE localAudio OR vaultCandidate
        )
        SELECT trackRefId, localAudio FROM ranked_wave_sources
        ORDER BY CASE WHEN localAudio AND sourceRank <= 8 THEN 0 ELSE 1 END, RANDOM()
        LIMIT :limit
    """)
    suspend fun collectionWaveCandidates(profileId: String, vaultAvailable: Boolean, limit: Int): List<CollectionWaveCandidate>

    // Restrict membership before the cap so non-personal library rows cannot displace saved music.
    @Query(LIBRARY_WAVE_SOURCES + """
        SELECT trackRefId FROM wave_sources
        WHERE localAudio OR vaultCandidate
        ORDER BY CASE WHEN recordingId IN (:recommended) THEN 0 ELSE 1 END, addedAt DESC, trackRefId
        LIMIT :limit
    """)
    suspend fun similarLibraryCandidates(
        profileId: String, vaultAvailable: Boolean, recommended: List<String>, limit: Int,
    ): List<String>

    @Query(LIBRARY_MEMBERSHIP + """
        SELECT EXISTS (SELECT 1 FROM members WHERE local_user_track_ref_id = :refId)
    """)
    suspend fun isPersonalMember(profileId: String, refId: String): Boolean

    @Query(
        """
        WITH eligible AS (
        SELECT u.local_user_track_ref_id AS id,
               coalesce(nullif(lower(trim((SELECT r.display_artist FROM recording_projection r
                   WHERE r.local_recording_id=u.local_recording_id AND r.is_deleted=0))), ''),
                   nullif(lower(trim(u.raw_artist)), ''), u.local_user_track_ref_id) AS artist,
               CASE WHEN :randomOrder THEN RANDOM() ELSE (
                   SELECT MAX(l.added_at_ms) FROM library_entry l
                   WHERE l.local_user_track_ref_id = u.local_user_track_ref_id
                     AND l.server_profile_id = :profileId AND l.removed_at_ms IS NULL
               ) END AS priority
        FROM user_track_ref u
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND (:restrictTrackIds = 0 OR u.local_user_track_ref_id IN (:onlyTrackIds))
          AND (:onlyArtist IS NULL OR lower(trim(u.raw_artist)) = lower(trim(:onlyArtist))
              OR EXISTS (SELECT 1 FROM recording_projection r WHERE r.local_recording_id=u.local_recording_id
                  AND r.is_deleted=0 AND lower(trim(r.display_artist))=lower(trim(:onlyArtist))))
          AND (:excludeSnapshot IS NULL OR NOT EXISTS (
              SELECT 1 FROM queue_entry e JOIN user_track_ref queued
                ON queued.local_user_track_ref_id = e.local_user_track_ref_id
              WHERE e.queue_snapshot_id = :excludeSnapshot AND
                (queued.local_user_track_ref_id = u.local_user_track_ref_id
                 OR queued.server_recording_id = u.server_recording_id)
          ))
          AND """ + WAVE_ALLOWED + """
          AND (
              EXISTS (
                  SELECT 1 FROM library_entry l
                  WHERE l.local_user_track_ref_id = u.local_user_track_ref_id
                    AND l.server_profile_id = :profileId AND l.removed_at_ms IS NULL
              )
              OR (:includePlaylist = 1 AND EXISTS (
                  SELECT 1 FROM playlist_entry e JOIN playlist p USING(server_profile_id, local_playlist_id)
                  WHERE e.local_user_track_ref_id=u.local_user_track_ref_id AND e.server_profile_id=:profileId
                    AND e.removed_at_ms IS NULL AND p.deleted_at_ms IS NULL AND p.playlist_type='MANUAL'
                    AND (p.owner_named=1 OR (
                        :requireWaveAudio = 1 AND :restrictTrackIds = 1
                        AND p.local_playlist_id IN (:confirmedPlaylistIds) AND p.wave_analysis_json IS NOT NULL
                        AND NOT EXISTS (
                            SELECT 1 FROM library_entry l WHERE l.server_profile_id=:profileId
                              AND l.local_user_track_ref_id=u.local_user_track_ref_id
                        )
                    ))
              ))
              OR (:includePlaylist = 1 AND u.local_user_track_ref_id IN (
                  SELECT """ + MOMENT_TRACK_REF + """ FROM moment_entry e JOIN moment_playlist p
                    ON e.playlistId=p.id AND p.profile=e.profile
                  WHERE e.profile=:profileId AND NOT p.deleted AND NOT e.deleted
              ))
              OR (
                  :includeSyncedCatalog = 1 AND :vaultAvailable = 1 AND u.sync_state = 'CLEAN'
                  AND u.server_user_track_ref_id IS NOT NULL AND u.server_recording_id IS NOT NULL
                  AND u.resolution_status = 'RESOLVED'
                  AND NOT EXISTS (
                      SELECT 1 FROM library_entry l
                      WHERE l.local_user_track_ref_id = u.local_user_track_ref_id
                        AND l.server_profile_id = :profileId AND l.removed_at_ms IS NOT NULL
                  )
              )
          )
          AND (
              EXISTS (
                  SELECT 1 FROM local_audio_state a
                  WHERE a.local_user_track_ref_id = u.local_user_track_ref_id
                    AND a.status = 'AVAILABLE'
                    AND (a.persisted_uri_permission = 1 OR a.content_uri LIKE 'content://media/%')
              )
              OR EXISTS (
                  SELECT 1 FROM download_intent d
                  WHERE d.local_user_track_ref_id = u.local_user_track_ref_id
                    AND (d.server_profile_id = :profileId OR (:profileId = 'legacy-unscoped' AND d.server_profile_id IS NULL))
                    AND d.state = 'COMPLETED'
              )
              OR (:vaultAvailable = 1 AND u.server_user_track_ref_id IS NOT NULL
                  AND u.server_recording_id IS NOT NULL AND u.resolution_status = 'RESOLVED'
                  AND (:requireWaveAudio = 0 OR EXISTS (
                      SELECT 1 FROM library_entry l
                      WHERE l.local_user_track_ref_id = u.local_user_track_ref_id
                        AND l.server_profile_id = :profileId AND l.removed_at_ms IS NULL
                        AND l.availability_status = 'VAULT'
                  ) OR (:includeSyncedCatalog = 1 AND u.sync_state = 'CLEAN' AND NOT EXISTS (
                      SELECT 1 FROM library_entry l
                      WHERE l.local_user_track_ref_id = u.local_user_track_ref_id AND l.server_profile_id = :profileId
                  )) OR EXISTS (
                      SELECT 1 FROM local_audio_state a
                      WHERE a.local_user_track_ref_id = u.local_user_track_ref_id AND a.server_audio_variant_id IS NOT NULL
                  )))
          )
        ), ranked AS (
            SELECT id, priority,
                   CASE WHEN :balanceArtists THEN row_number() OVER (PARTITION BY artist ORDER BY priority DESC, id)
                        ELSE 0 END AS artist_rank
            FROM eligible
        )
        SELECT id FROM ranked ORDER BY artist_rank, priority DESC, id
        LIMIT :limit
        """,
    )
    suspend fun playbackCandidates(
        profileId: String, vaultAvailable: Boolean, limit: Int,
        randomOrder: Boolean = true, excludeSnapshot: String? = null,
        includeSyncedCatalog: Boolean = false,
        onlyArtist: String? = null,
        balanceArtists: Boolean = false,
        requireWaveAudio: Boolean = false,
        onlyTrackIds: List<String> = emptyList(),
        restrictTrackIds: Boolean = onlyTrackIds.isNotEmpty(),
        includePlaylist: Boolean = false,
        confirmedPlaylistIds: List<String> = emptyList(),
    ): List<String>

    @Query("""
        SELECT EXISTS (
            SELECT 1 FROM user_track_ref u
            WHERE u.server_profile_id = :profileId AND u.local_user_track_ref_id = :refId
              AND u.deleted_at_ms IS NULL AND """ + WAVE_ALLOWED + """
        )
    """)
    suspend fun wavePlaybackAllowed(profileId: String, refId: String): Boolean

    @Query(WAVE_RECORDINGS + """
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND u.local_user_track_ref_id IN (:refIds)
        """)
    suspend fun waveRecordings(profileId: String, refIds: List<String>): List<WaveRecordingRow>

    // Older Vault snapshots may lack raw_duration_ms. Only use evidence for the
    // same reference or a confirmed recording in this profile, never a title match.
    @Query("""
        SELECT u.local_user_track_ref_id AS refId, COALESCE(
            CASE WHEN r.duration_ms BETWEEN 1 AND 604800000 THEN r.duration_ms END,
            CASE WHEN u.raw_duration_ms BETWEEN 1 AND 604800000 THEN u.raw_duration_ms END,
            (SELECT a.duration_ms FROM local_audio_state a
             WHERE a.local_user_track_ref_id = u.local_user_track_ref_id AND a.status = 'AVAILABLE'
               AND a.duration_ms BETWEEN 1 AND 604800000
             ORDER BY a.updated_at_ms DESC, a.local_audio_state_id LIMIT 1),
            (SELECT t.durationMs FROM catalog_edition_track t
             WHERE t.profile = u.server_profile_id AND t.recordingId = u.server_recording_id
               AND t.deleted = 0 AND t.durationMs BETWEEN 1 AND 604800000
             ORDER BY t.sequence DESC, t.trackId LIMIT 1),
            (SELECT CASE WHEN json_valid(m.payload_json) THEN
                CASE WHEN json_type(m.payload_json, '$.playback_window_v1.duration_ms') = 'integer'
                    THEN json_extract(m.payload_json, '$.playback_window_v1.duration_ms') END END
             FROM track_metadata_projection m WHERE m.server_profile_id = u.server_profile_id
               AND m.local_user_track_ref_id = u.local_user_track_ref_id)
        ) AS durationMs
        FROM user_track_ref u LEFT JOIN recording_projection r ON r.local_recording_id = u.local_recording_id
            AND r.is_deleted = 0 AND r.redirect_server_recording_id IS NULL
        WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
          AND u.local_user_track_ref_id IN (:refIds)
    """)
    suspend fun waveDurations(profileId: String, refIds: List<String>): List<WaveDurationRow>

    @Query(WAVE_RECORDINGS + """
        WHERE u.server_profile_id = :profileId
          AND u.local_user_track_ref_id IN (SELECT local_user_track_ref_id FROM queue_entry
              WHERE queue_snapshot_id = :snapshotId)
        """)
    suspend fun queuedWaveRecordings(profileId: String, snapshotId: String): List<WaveRecordingRow>

    @Query("""
        SELECT local_user_track_ref_id AS refId, variation_kind AS kind,
               variation_surface AS surface,
               count(*) AS plays, sum(CASE WHEN wave_end_reason IN ('SLEEP_TIMER', 'AUTO', 'ERROR', 'EXIT') THEN 0
                   WHEN played_ms < 30000 OR completion_ratio <= 0.2 THEN 1 ELSE 0 END) AS skips
        FROM """ + RECOMMENDATION_OUTCOMES + """
        WHERE server_profile_id = :profile AND started_at_ms > :since AND started_at_ms <= :through
          AND (event_origin = 'RECOMMENDED' OR (event_origin = 'WAVE' AND variation_surface = 'personal_wave'))
          AND local_user_track_ref_id IN (:refs)
        GROUP BY local_user_track_ref_id, kind, surface
    """)
    suspend fun variationOutcomes(profile: String, since: Long, through: Long, refs: List<String>): List<VariationOutcomeRow>

    @Query(WAVE_RECORDINGS + """
        WHERE u.server_profile_id = :profile AND u.local_user_track_ref_id IN (
            SELECT local_user_track_ref_id FROM """ + RECOMMENDATION_OUTCOMES + """ WHERE server_profile_id = :profile
            AND started_at_ms > :since AND started_at_ms <= :through
            AND (event_origin = 'RECOMMENDED' OR (event_origin = 'WAVE' AND variation_surface = 'personal_wave')))
        AND u.local_user_track_ref_id > :after ORDER BY u.local_user_track_ref_id LIMIT 200
    """)
    suspend fun variationHistoryRefs(profile: String, since: Long, through: Long, after: String): List<WaveRecordingRow>

    @Query(WAVE_RECORDINGS + """
        JOIN user_track_preference p ON p.local_user_track_ref_id = u.local_user_track_ref_id
        WHERE u.server_profile_id = :profileId AND p.server_profile_id = :profileId
          AND p.preference = 'LIKED' AND """ + WAVE_ALLOWED + """
          AND u.deleted_at_ms IS NULL AND COALESCE(r.is_deleted, 0) = 0
          AND r.redirect_server_recording_id IS NULL AND p.local_user_track_ref_id > :after
        ORDER BY p.local_user_track_ref_id LIMIT :limit
        """)
    suspend fun likedWaveRecordings(profileId: String, after: String, limit: Int): List<WaveRecordingRow>

    @Query("""
        SELECT track.*, activity.lastPlayedAtMs
        FROM (""" + WAVE_RECORDINGS + """
            WHERE u.server_profile_id = :profileId AND u.local_user_track_ref_id > :after
        ) track
        JOIN (
            SELECT refId, max(startedAt) AS lastPlayedAtMs FROM (
                SELECT local_user_track_ref_id AS refId, started_at_ms AS startedAt FROM """ + RECENT_WAVE_LISTENS + """
                WHERE server_profile_id = :profileId
                  AND local_user_track_ref_id > :after AND started_at_ms > :since AND started_at_ms <= :now
                UNION ALL
                SELECT e.local_user_track_ref_id AS refId, s.active_session_started_at_ms AS startedAt
                FROM queue_snapshot s
                JOIN queue_entry e ON e.queue_snapshot_id = s.queue_snapshot_id AND e.queue_entry_id = s.current_entry_id
                WHERE s.is_active = 1 AND COALESCE(s.server_profile_id, 'legacy-unscoped') = :profileId
                  AND s.active_listening_event_id IS NOT NULL AND s.active_session_observed_played_ms > 0
                  AND s.session_excluded_from_taste = 0 AND s.active_listen_excluded_from_taste = 0
                  AND e.local_user_track_ref_id > :after
                  AND s.active_session_started_at_ms > :since AND s.active_session_started_at_ms <= :now
            ) GROUP BY refId
        ) activity ON activity.refId = track.refId
        ORDER BY track.refId LIMIT :limit
    """)
    suspend fun recentlyPlayedWaveRecordings(
        profileId: String, since: Long, now: Long, after: String, limit: Int,
    ): List<RecentlyPlayedWaveRecording>

    @Query("""
        WITH listens AS (
            SELECT coalesce(server_recording_id, local_user_track_ref_id) AS recordingKey,
                   listening_event_id, started_at_ms, event_origin, played_ms, break_after,
                   CASE WHEN excluded_from_taste = 0 AND coalesce(session_start_position_ms, 0) <= 5000
                         AND (event_origin IN ('ORGANIC', 'SEARCH', 'PLAYLIST', 'RECOMMENDED')
                              OR (event_origin = 'WAVE' AND variation_surface = 'personal_wave'))
                         AND (completion_ratio >= 0.6 OR (completion_ratio IS NULL AND played_ms >= 30000))
                        THEN 1 ELSE 0 END AS qualified
            FROM """ + RECOMMENDATION_SEQUENCE + """
            WHERE server_profile_id = :profile AND started_at_ms > :since AND started_at_ms <= :now AND played_ms > 0
        ), sequential AS (
            SELECT *, lag(recordingKey) OVER chron AS previousKey,
                   lag(CASE WHEN break_after = 0 THEN qualified ELSE 0 END) OVER chron AS previousQualified,
                   lag(started_at_ms) OVER chron AS previousStart, lag(played_ms) OVER chron AS previousPlayed
            FROM listens
            WINDOW chron AS (ORDER BY started_at_ms, listening_event_id)
        ), favorites AS (
            SELECT recordingKey FROM sequential
            WHERE qualified = 1
            GROUP BY recordingKey
            HAVING count(DISTINCT CASE WHEN event_origin IN ('ORGANIC', 'SEARCH')
                                      THEN started_at_ms / 86400000 END) >= 2
                OR max(CASE WHEN previousKey = recordingKey AND previousQualified = 1
                              AND started_at_ms - previousStart BETWEEN max(1000, previousPlayed - 5000) AND 1200000
                             THEN 1 ELSE 0 END) = 1
        )
        SELECT u.local_user_track_ref_id FROM user_track_ref u
        WHERE u.server_profile_id = :profile AND u.local_user_track_ref_id IN (:refIds)
          AND coalesce(u.server_recording_id, u.local_user_track_ref_id) IN (SELECT recordingKey FROM favorites)
          AND (:ranked OR EXISTS (
              SELECT 1 FROM user_track_preference p
              WHERE p.server_profile_id = :profile AND p.local_user_track_ref_id = u.local_user_track_ref_id
                AND p.preference = 'LIKED' AND p.excluded_from_taste = 0
          ))
    """)
    suspend fun favoriteWaveRefs(profile: String, since: Long, now: Long, refIds: List<String>, ranked: Boolean): List<String>

    @Upsert suspend fun upsertTrackRef(row: UserTrackRefEntity)
    @Upsert suspend fun upsertTrackRefs(rows: List<UserTrackRefEntity>)
    @Upsert suspend fun upsertEntry(row: LibraryEntryEntity)
    @Query("""SELECT * FROM user_track_ref WHERE server_profile_id = :profileId AND deleted_at_ms IS NULL
        AND raw_title COLLATE NOCASE IN (:titles)""")
    suspend fun tracksByImportTitles(profileId: String, titles: List<String>): List<UserTrackRefEntity>
    @Upsert suspend fun upsertEntries(rows: List<LibraryEntryEntity>)
    @Upsert suspend fun upsertPreference(row: UserTrackPreferenceEntity)
    @Query("SELECT * FROM user_track_preference WHERE local_user_track_ref_id = :trackRefId") suspend fun preference(trackRefId: String): UserTrackPreferenceEntity?
    @Query("SELECT * FROM user_track_preference WHERE local_user_track_ref_id = :trackRefId") fun observePreference(trackRefId: String): Flow<UserTrackPreferenceEntity?>
    @Query("SELECT * FROM user_track_preference WHERE server_profile_id = :profileId ORDER BY updated_at_ms DESC, local_user_track_ref_id ASC LIMIT :limit") fun preferencesForProfile(profileId: String, limit: Int): Flow<List<UserTrackPreferenceEntity>>
    @Query("SELECT * FROM library_entry WHERE removed_at_ms IS NULL ORDER BY added_at_ms DESC LIMIT :limit") fun activeEntries(limit: Int): Flow<List<LibraryEntryEntity>>
    @Query("SELECT * FROM library_entry ORDER BY added_at_ms DESC LIMIT :limit") fun entries(limit: Int): Flow<List<LibraryEntryEntity>>
    @Query("SELECT * FROM library_entry WHERE server_profile_id = :profileId AND removed_at_ms IS NULL ORDER BY added_at_ms DESC LIMIT :limit") fun activeEntriesForProfile(profileId: String, limit: Int): Flow<List<LibraryEntryEntity>>
    @Query("SELECT * FROM library_entry WHERE server_profile_id = 'legacy-unscoped' AND removed_at_ms IS NULL ORDER BY added_at_ms DESC LIMIT :limit") fun activeLegacyEntries(limit: Int): Flow<List<LibraryEntryEntity>>
    @Query("SELECT * FROM library_entry WHERE server_profile_id = :profileId ORDER BY added_at_ms DESC LIMIT :limit") fun entriesForProfile(profileId: String, limit: Int): Flow<List<LibraryEntryEntity>>
    @Query("SELECT * FROM library_entry WHERE server_profile_id = 'legacy-unscoped' ORDER BY added_at_ms DESC LIMIT :limit") fun legacyEntries(limit: Int): Flow<List<LibraryEntryEntity>>
    @Query("SELECT * FROM user_track_ref WHERE local_user_track_ref_id = :localId") suspend fun trackRef(localId: String): UserTrackRefEntity?
    @Query("SELECT * FROM user_track_ref WHERE server_profile_id = :profileId AND server_user_track_ref_id = :serverId LIMIT 1") suspend fun trackRefByServerId(profileId: String, serverId: String): UserTrackRefEntity?
    @Query("SELECT * FROM user_track_ref WHERE server_profile_id = :profileId AND server_user_track_ref_id IN (:serverIds) AND deleted_at_ms IS NULL ORDER BY updated_at_ms DESC, local_user_track_ref_id ASC LIMIT :limit") suspend fun trackRefsByServerIds(profileId: String, serverIds: List<String>, limit: Int): List<UserTrackRefEntity>
    @Query("SELECT * FROM user_track_ref WHERE server_profile_id = :profileId AND server_recording_id = :recordingId AND deleted_at_ms IS NULL ORDER BY server_user_track_ref_id IS NULL, server_user_track_ref_id, created_at_ms, local_user_track_ref_id LIMIT 1") suspend fun trackRefByRecording(profileId: String, recordingId: String): UserTrackRefEntity?
    // An earlier alias can still be pending when the same recording is playable in Vault.
    @Query("""
        SELECT u.* FROM user_track_ref u
        WHERE u.server_profile_id = :profileId AND u.server_recording_id IN (:recordingIds)
          AND u.deleted_at_ms IS NULL AND u.local_user_track_ref_id = (
            SELECT candidate.local_user_track_ref_id FROM user_track_ref candidate
            LEFT JOIN library_entry l ON l.server_profile_id = candidate.server_profile_id
              AND l.local_user_track_ref_id = candidate.local_user_track_ref_id
              AND l.availability_status = 'VAULT' AND l.server_library_entry_id IS NOT NULL
              AND l.removed_at_ms IS NULL AND candidate.resolution_status = 'RESOLVED'
            WHERE candidate.server_profile_id = u.server_profile_id
              AND candidate.server_recording_id = u.server_recording_id AND candidate.deleted_at_ms IS NULL
            ORDER BY candidate.server_user_track_ref_id IS NULL, l.server_library_entry_id IS NULL,
                     candidate.server_user_track_ref_id, candidate.created_at_ms, candidate.local_user_track_ref_id LIMIT 1
        ) ORDER BY u.updated_at_ms DESC, u.local_user_track_ref_id ASC LIMIT :limit
    """)
    suspend fun trackRefsByServerRecordings(profileId: String, recordingIds: List<String>, limit: Int): List<UserTrackRefEntity>
    @Query("SELECT * FROM user_track_ref WHERE local_user_track_ref_id IN (:localIds) LIMIT :limit") suspend fun trackRefs(localIds: List<String>, limit: Int): List<UserTrackRefEntity>
    @Query("SELECT u.* FROM user_track_ref u WHERE u.server_profile_id = :profileId AND u.local_recording_id IN (:recordingIds) AND u.deleted_at_ms IS NULL AND u.local_user_track_ref_id = (SELECT candidate.local_user_track_ref_id FROM user_track_ref candidate WHERE candidate.server_profile_id = u.server_profile_id AND candidate.local_recording_id = u.local_recording_id AND candidate.deleted_at_ms IS NULL ORDER BY candidate.server_user_track_ref_id IS NULL, candidate.server_user_track_ref_id, candidate.created_at_ms, candidate.local_user_track_ref_id LIMIT 1) ORDER BY u.local_recording_id LIMIT :limit") suspend fun trackRefsByRecordings(profileId: String, recordingIds: List<String>, limit: Int): List<UserTrackRefEntity>
    @Query("SELECT * FROM library_entry WHERE local_library_entry_id = :localId") suspend fun entry(localId: String): LibraryEntryEntity?
    @Query("SELECT * FROM library_entry WHERE server_profile_id = :profileId AND server_library_entry_id = :serverId LIMIT 1") suspend fun entryByServerId(profileId: String, serverId: String): LibraryEntryEntity?
    @Query("SELECT * FROM library_entry WHERE local_user_track_ref_id = :trackRefId LIMIT 1") suspend fun entryForTrack(trackRefId: String): LibraryEntryEntity?
    @Query("SELECT count(*) FROM user_track_ref") suspend fun trackRefCount(): Int
    @Query("SELECT count(*) FROM library_entry") suspend fun entryCount(): Int
}

@Dao
interface ImportReviewDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertJob(row: LocalImportJobEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertEntries(rows: List<LocalImportEntryEntity>)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDecision(row: LocalMatchDecisionEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertCandidates(rows: List<LocalMatchCandidateEntity>)

    @Query("SELECT * FROM local_import_job WHERE import_job_id = :jobId")
    suspend fun job(jobId: String): LocalImportJobEntity?

    @Query("SELECT * FROM local_import_job WHERE server_profile_id = :profileId AND adapter_id = :adapterId AND input_sha256 = :inputSha256 AND (source_uri = :sourceUri OR (source_uri IS NULL AND :sourceUri IS NULL)) LIMIT 1")
    suspend fun jobByIdentity(profileId: String, adapterId: String, inputSha256: String, sourceUri: String?): LocalImportJobEntity?

    @Query("SELECT * FROM local_import_job WHERE server_profile_id = :profileId ORDER BY updated_at_ms DESC LIMIT 1")
    fun observeLatestJob(profileId: String): Flow<LocalImportJobEntity?>

    @Query("SELECT * FROM local_import_entry WHERE import_job_id = :jobId ORDER BY source_position ASC LIMIT :limit")
    suspend fun entries(jobId: String, limit: Int): List<LocalImportEntryEntity>

    @Query("SELECT * FROM local_import_entry WHERE import_job_id = :jobId ORDER BY source_position ASC LIMIT :limit")
    fun observeEntries(jobId: String, limit: Int): Flow<List<LocalImportEntryEntity>>

    @Query("SELECT * FROM local_import_entry WHERE import_entry_id = :entryId")
    suspend fun entry(entryId: String): LocalImportEntryEntity?

    @Query("SELECT * FROM match_decision WHERE decision_id = :decisionId")
    suspend fun decision(decisionId: String): LocalMatchDecisionEntity?

    @Query("SELECT * FROM match_decision WHERE import_entry_id = :entryId AND idempotency_key = :idempotencyKey LIMIT 1")
    suspend fun decisionByIdempotency(entryId: String, idempotencyKey: String): LocalMatchDecisionEntity?

    @Query("SELECT * FROM match_decision WHERE import_entry_id = :entryId AND decision_kind = 'EVALUATION' ORDER BY created_at_ms DESC, decision_id DESC LIMIT 1")
    suspend fun latestEvaluation(entryId: String): LocalMatchDecisionEntity?

    @Query("SELECT * FROM match_decision WHERE supersedes_decision_id = :decisionId LIMIT 1")
    suspend fun successor(decisionId: String): LocalMatchDecisionEntity?

    @Query("SELECT d.* FROM match_decision d JOIN local_import_entry e ON e.import_entry_id = d.import_entry_id WHERE e.import_job_id = :jobId ORDER BY d.created_at_ms ASC, d.decision_id ASC")
    fun observeDecisionsForJob(jobId: String): Flow<List<LocalMatchDecisionEntity>>

    @Query("SELECT * FROM match_candidate WHERE candidate_id = :candidateId")
    suspend fun candidate(candidateId: String): LocalMatchCandidateEntity?

    @Query("SELECT * FROM match_candidate WHERE decision_id = :decisionId ORDER BY rank ASC LIMIT :limit")
    suspend fun candidates(decisionId: String, limit: Int): List<LocalMatchCandidateEntity>

    @Query("SELECT * FROM match_candidate WHERE decision_id = :decisionId ORDER BY rank ASC LIMIT :limit")
    fun observeCandidates(decisionId: String, limit: Int): Flow<List<LocalMatchCandidateEntity>>

    @Query("UPDATE local_import_entry SET workflow_state = :workflowState, selected_local_recording_id = :recordingId, latest_decision_id = :decisionId, last_error_code = :errorCode, updated_at_ms = :nowMs WHERE import_entry_id = :entryId AND ((latest_decision_id IS NULL AND :expectedDecisionId IS NULL) OR latest_decision_id = :expectedDecisionId)")
    suspend fun advanceEntry(
        entryId: String,
        expectedDecisionId: String?,
        workflowState: String,
        recordingId: String?,
        decisionId: String,
        errorCode: String?,
        nowMs: Long,
    ): Int

    @Query("UPDATE local_import_entry SET source_availability = :availability, persisted_uri_permission = :persistedPermission, updated_at_ms = :nowMs WHERE import_entry_id = :entryId")
    suspend fun updateSourceAvailability(entryId: String, availability: String, persistedPermission: Boolean, nowMs: Long): Int

    @Query("UPDATE local_import_job SET state = :newState, updated_at_ms = :nowMs, completed_at_ms = :completedAtMs WHERE import_job_id = :jobId AND state = :expectedState")
    suspend fun transitionJobState(
        jobId: String,
        expectedState: String,
        newState: String,
        nowMs: Long,
        completedAtMs: Long?,
    ): Int

    @Query("UPDATE local_import_job SET state = :state, checkpoint_position = :checkpointPosition, review_required_count = :reviewRequiredCount, resolved_count = :resolvedCount, no_match_count = :noMatchCount, unresolved_count = :unresolvedCount, failed_count = :failedCount, report_json = :reportJson, updated_at_ms = :nowMs, completed_at_ms = :completedAtMs WHERE import_job_id = :jobId")
    suspend fun updateJobSummary(
        jobId: String,
        state: String,
        checkpointPosition: Int,
        reviewRequiredCount: Int,
        resolvedCount: Int,
        noMatchCount: Int,
        unresolvedCount: Int,
        failedCount: Int,
        reportJson: String,
        nowMs: Long,
        completedAtMs: Long?,
    ): Int
}

@Dao
interface ServerFeatureProjectionDao {
    @Upsert
    suspend fun upsertRemoteImportJob(row: RemoteImportJobProjectionEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertRemoteImportJobIfMissing(row: RemoteImportJobProjectionEntity)

    @Query("SELECT * FROM remote_import_job_projection WHERE server_profile_id = :profileId AND import_job_id = :importJobId")
    suspend fun remoteImportJob(profileId: String, importJobId: String): RemoteImportJobProjectionEntity?

    @Query("SELECT * FROM remote_import_job_projection WHERE import_job_id = :importJobId LIMIT 1")
    suspend fun remoteImportJobById(importJobId: String): RemoteImportJobProjectionEntity?

    @Query("SELECT * FROM remote_import_job_projection WHERE server_profile_id = :profileId ORDER BY updated_at_ms DESC LIMIT :limit")
    fun observeRemoteImportJobs(profileId: String, limit: Int): Flow<List<RemoteImportJobProjectionEntity>>

    @Upsert
    suspend fun upsertVaultUploadIntent(row: VaultUploadIntentEntity)

    @Query("SELECT * FROM vault_upload_intent WHERE upload_intent_id = :intentId")
    suspend fun vaultUploadIntent(intentId: String): VaultUploadIntentEntity?

    @Query("SELECT * FROM vault_upload_intent WHERE server_profile_id = :profileId AND state IN (:states) ORDER BY updated_at_ms ASC LIMIT :limit")
    suspend fun pendingVaultUploadIntents(profileId: String, states: List<String>, limit: Int): List<VaultUploadIntentEntity>

    @Query("SELECT * FROM vault_upload_intent WHERE server_profile_id = :profileId ORDER BY updated_at_ms DESC LIMIT :limit")
    fun observeVaultUploadIntents(profileId: String, limit: Int): Flow<List<VaultUploadIntentEntity>>

    @Upsert
    suspend fun upsertRecommendationResponseSnapshot(row: RecommendationResponseSnapshotEntity)

    @Query("SELECT * FROM recommendation_response_snapshot WHERE server_profile_id = :profileId AND recommendation_request_id = :requestId")
    suspend fun recommendationResponseSnapshot(profileId: String, requestId: String): RecommendationResponseSnapshotEntity?

    @Query("SELECT * FROM recommendation_response_snapshot WHERE server_profile_id = :profileId ORDER BY received_at_ms DESC LIMIT :limit")
    fun observeRecommendationResponseSnapshots(profileId: String, limit: Int): Flow<List<RecommendationResponseSnapshotEntity>>
}

@Dao
interface PlaylistDao {
    @Query("""SELECT server_playlist_id AS serverId, name AS title, owner_named AS ownerNamed,
        server_profile_id AS profile FROM playlist
        WHERE server_profile_id=:profile AND playlist_type='MANUAL'
          AND deleted_at_ms IS NULL AND server_playlist_id IS NOT NULL ORDER BY owner_named DESC, server_playlist_id""")
    fun observeAnalysisTitles(profile: String): Flow<List<PlaylistAnalysisTitle>>

    @Query("""SELECT * FROM playlist WHERE server_profile_id=:profile AND server_playlist_id IN (:ids)
        AND playlist_type='MANUAL' AND deleted_at_ms IS NULL""")
    suspend fun analysisLists(profile: String, ids: List<String>): List<PlaylistEntity>

    @Query("""SELECT DISTINCT p.local_playlist_id AS playlistId, u.server_user_track_ref_id AS serverRef
        FROM playlist p JOIN playlist_entry e USING(server_profile_id, local_playlist_id)
        JOIN user_track_ref u USING(server_profile_id, local_user_track_ref_id)
        WHERE p.server_profile_id=:profile AND p.local_playlist_id IN (:ids) AND p.playlist_type='MANUAL'
          AND p.deleted_at_ms IS NULL AND e.removed_at_ms IS NULL AND u.deleted_at_ms IS NULL
        """)
    suspend fun serverMembers(profile: String, ids: List<String>): List<PlaylistServerMember>

    @Query("""UPDATE playlist SET wave_analysis_json=:snapshot
        WHERE server_profile_id=:profile AND server_playlist_id=:serverId AND name=:title
          AND playlist_type='MANUAL' AND deleted_at_ms IS NULL
          AND wave_analysis_json IS NOT :snapshot""")
    suspend fun saveAnalysis(profile: String, serverId: String, title: String, snapshot: String?)

    @Query("""SELECT wave_analysis_json FROM playlist
        WHERE server_profile_id=:profile AND wave_analysis_json IS NOT NULL""")
    fun observeAnalysisCache(profile: String): Flow<List<String>>

    @Query("""UPDATE playlist SET wave_analysis_json=NULL
        WHERE server_profile_id=:profile AND wave_analysis_json IN (:snapshots)""")
    suspend fun discardAnalysis(profile: String, snapshots: List<String>)

    // Edits to duplicate entries and reordering do not change the set of tracks.
    @Query("""UPDATE playlist SET wave_analysis_json=NULL
        WHERE server_profile_id=:profile AND local_playlist_id=:playlist AND wave_analysis_json IS NOT NULL
          AND NOT EXISTS (SELECT 1 FROM playlist_entry
              WHERE server_profile_id=:profile AND local_playlist_id=:playlist AND local_user_track_ref_id=:track
                AND local_playlist_entry_id<>:entry AND removed_at_ms IS NULL)""")
    suspend fun invalidateAnalysis(profile: String, playlist: String, track: String, entry: String)

    @Query("""UPDATE playlist SET wave_analysis_json=NULL
        WHERE server_profile_id=:profile AND wave_analysis_json IS NOT NULL
          AND local_playlist_id IN (SELECT local_playlist_id FROM playlist_entry
              WHERE server_profile_id=:profile AND local_user_track_ref_id=:track AND removed_at_ms IS NULL)""")
    suspend fun invalidateTrackAnalysis(profile: String, track: String)

    @Query("""SELECT * FROM playlist WHERE server_profile_id=:profile
        AND (owner_named=1 OR (:includeAnalyzed AND wave_analysis_json IS NOT NULL))
        AND playlist_type='MANUAL' AND deleted_at_ms IS NULL""")
    suspend fun ownerNamed(profile: String, includeAnalyzed: Boolean = false): List<PlaylistEntity>

    @Query("""
        SELECT DISTINCT p.local_playlist_id AS playlistId, u.local_user_track_ref_id AS refId
        FROM playlist p JOIN playlist_entry e USING(server_profile_id, local_playlist_id)
        JOIN user_track_ref u USING(server_profile_id, local_user_track_ref_id)
        WHERE p.server_profile_id=:profileId AND (p.owner_named=1 OR (:includeAnalyzed AND p.wave_analysis_json IS NOT NULL))
          AND p.playlist_type='MANUAL'
          AND p.deleted_at_ms IS NULL AND e.removed_at_ms IS NULL AND u.deleted_at_ms IS NULL
          AND """ + WAVE_ALLOWED)
    suspend fun waveMembers(profileId: String, includeAnalyzed: Boolean = false): List<PlaylistWaveMember>

    @Query("SELECT * FROM moment_playlist WHERE profile=:profile AND NOT deleted")
    suspend fun momentNames(profile: String): List<app.autplay.data.local.MomentPlaylist>

    @Query("""
        SELECT DISTINCT 'moments:' || p.id AS playlistId, u.local_user_track_ref_id AS refId
        FROM moment_playlist p JOIN moment_entry e ON e.playlistId=p.id AND p.profile=e.profile
        JOIN user_track_ref u ON u.server_profile_id=e.profile
            AND u.local_user_track_ref_id = """ + MOMENT_TRACK_REF + """
        WHERE p.profile=:profileId AND NOT p.deleted AND NOT e.deleted AND u.deleted_at_ms IS NULL
          AND """ + WAVE_ALLOWED)
    suspend fun momentMembers(profileId: String): List<PlaylistWaveMember>

    @Upsert suspend fun upsertPlaylist(row: PlaylistEntity)
    // Deleting a playlist emits one journal event for the parent, never one per entry.
    // Only settle pending removals from that exact event. Preserve unrelated local edits.
    @Query("""
        UPDATE playlist_entry SET removed_at_ms = COALESCE(removed_at_ms, :now),
            active_position_key = NULL, sync_state = 'CLEAN'
        WHERE server_profile_id = :profile AND local_playlist_id = :playlistId AND (
            (sync_state = 'CLEAN' AND (removed_at_ms IS NULL OR active_position_key IS NOT NULL))
            OR (sync_state = 'DIRTY' AND removed_at_ms IS NOT NULL AND last_local_sequence = :sequence)
        )
    """)
    suspend fun applyPlaylistDeletion(profile: String, playlistId: String, now: Long, sequence: Long?)

    @Upsert suspend fun upsertEntry(row: PlaylistEntryEntity)
    @Upsert suspend fun upsertEntries(rows: List<PlaylistEntryEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertPlaylist(row: PlaylistEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertEntry(row: PlaylistEntryEntity)
    @Query("""
        SELECT DISTINCT e.local_playlist_id
        FROM playlist_entry e JOIN playlist p ON p.local_playlist_id = e.local_playlist_id
        WHERE e.local_user_track_ref_id = :trackRefId AND e.server_profile_id = :profileId
            AND e.removed_at_ms IS NULL AND p.server_profile_id = :profileId AND p.deleted_at_ms IS NULL
    """)
    fun observeContainingPlaylists(profileId: String, trackRefId: String): Flow<List<String>>

    @Query("SELECT * FROM playlist_entry WHERE local_playlist_id = :playlistId AND removed_at_ms IS NULL ORDER BY active_position_key ASC LIMIT :limit") fun activeEntries(playlistId: String, limit: Int): Flow<List<PlaylistEntryEntity>>
    @Query("""
        SELECT * FROM playlist_entry
        WHERE local_playlist_id = :playlistId AND local_playlist_entry_id != :entryId
            AND active_position_key >= :position
        ORDER BY active_position_key LIMIT 1
    """)
    suspend fun nextEntryAtPosition(playlistId: String, entryId: String, position: String): PlaylistEntryEntity?
    @Query("""
        SELECT COUNT(*) + 1 FROM playlist_entry
        WHERE local_playlist_id = :playlistId AND local_playlist_entry_id != :entryId AND active_position_key < :position
    """)
    suspend fun positionInPlaylist(playlistId: String, entryId: String, position: String): Int
    @Query("UPDATE playlist_entry SET position_key = :positionKey, active_position_key = :positionKey WHERE local_playlist_entry_id = :entryId AND removed_at_ms IS NULL") suspend fun moveEntry(entryId: String, positionKey: String): Int
    @Query("SELECT count(*) FROM playlist_entry WHERE local_playlist_id = :playlistId AND removed_at_ms IS NULL") suspend fun activeEntryCount(playlistId: String): Int
    @Query("""
        SELECT e.local_playlist_entry_id AS entryId, e.local_user_track_ref_id AS trackRefId,
            (u.local_user_track_ref_id IS NULL OR u.deleted_at_ms IS NOT NULL OR u.resolution_status = 'CATALOG_ONLY') AS unavailable
        FROM playlist_entry e LEFT JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
            AND u.server_profile_id = :profile
        WHERE e.local_playlist_id = :playlistId AND e.server_profile_id = :profile AND e.removed_at_ms IS NULL
        ORDER BY e.active_position_key ASC LIMIT :limit
    """)
    suspend fun activeOrder(playlistId: String, profile: String, limit: Int): List<PlaylistOrderRow>

    @Query("""
        SELECT m.* FROM playlist_entry e
        JOIN track_metadata_projection m ON m.server_profile_id = e.server_profile_id
            AND m.local_user_track_ref_id = e.local_user_track_ref_id
        JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
            AND u.server_profile_id = :profile AND u.deleted_at_ms IS NULL
        WHERE e.local_playlist_id = :playlistId AND e.server_profile_id = :profile
            AND e.removed_at_ms IS NULL
            AND CASE
                WHEN :trackArtwork THEN m.artwork_sha256 IS NOT NULL AND m.artwork_sha256 != :placeholder
                WHEN json_valid(m.payload_json) THEN
                    json_type(m.payload_json, '$.fields.mb_release_id') = 'text' OR
                    json_extract(m.payload_json, '$.album_group_v1.provider') = 'MUSICBRAINZ'
                ELSE 0 END
        ORDER BY e.active_position_key ASC LIMIT :limit
    """)
    suspend fun playlistArtworkCandidates(
        playlistId: String, profile: String, trackArtwork: Boolean, placeholder: String, limit: Int,
    ): List<TrackMetadataEntity>

    @Query("""
        SELECT active_position_key FROM playlist_entry
        WHERE local_playlist_id = :playlistId AND removed_at_ms IS NULL
            AND (:upper IS NULL OR active_position_key < :upper)
            AND (:excluded IS NULL OR local_playlist_entry_id != :excluded)
        ORDER BY active_position_key DESC LIMIT 1
    """)
    suspend fun previousActivePosition(playlistId: String, upper: String?, excluded: String?): String?

    @Query("SELECT * FROM playlist WHERE local_playlist_id = :playlistId") suspend fun playlist(playlistId: String): PlaylistEntity?
    @Query("SELECT * FROM playlist WHERE server_profile_id = :profileId AND server_playlist_id = :serverId LIMIT 1") suspend fun playlistByServerId(profileId: String, serverId: String): PlaylistEntity?
    @Query("SELECT * FROM playlist WHERE deleted_at_ms IS NULL ORDER BY updated_at_ms DESC LIMIT :limit") fun activePlaylists(limit: Int): Flow<List<PlaylistEntity>>
    @Query("SELECT * FROM playlist WHERE server_profile_id = :profileId AND deleted_at_ms IS NULL ORDER BY updated_at_ms DESC LIMIT :limit") fun activePlaylistsForProfile(profileId: String, limit: Int): Flow<List<PlaylistEntity>>
    @Query("""
        SELECT p.*, (
            SELECT e.local_user_track_ref_id FROM playlist_entry e
            JOIN track_metadata_projection m ON m.server_profile_id = e.server_profile_id
                AND m.local_user_track_ref_id = e.local_user_track_ref_id AND m.artwork_sha256 IS NOT NULL
            JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
                AND u.server_profile_id = p.server_profile_id AND u.deleted_at_ms IS NULL
            WHERE e.local_playlist_id = p.local_playlist_id AND e.server_profile_id = p.server_profile_id
                AND e.removed_at_ms IS NULL
            ORDER BY e.position_key, e.local_playlist_entry_id LIMIT 1
        ) AS artworkTrackId
        FROM playlist p WHERE p.server_profile_id = :profileId AND p.deleted_at_ms IS NULL
        ORDER BY p.updated_at_ms DESC, p.local_playlist_id LIMIT :limit
    """)
    fun libraryPlaylists(profileId: String, limit: Int): Flow<List<LibraryPlaylistRow>>

    @Query("SELECT * FROM playlist WHERE server_profile_id = 'legacy-unscoped' AND deleted_at_ms IS NULL ORDER BY updated_at_ms DESC LIMIT :limit") fun activeLegacyPlaylists(limit: Int): Flow<List<PlaylistEntity>>
    @Query("SELECT * FROM playlist_entry WHERE local_playlist_entry_id = :entryId") suspend fun entry(entryId: String): PlaylistEntryEntity?
    @Query("SELECT * FROM playlist_entry WHERE server_profile_id = :profileId AND server_playlist_entry_id = :serverId LIMIT 1") suspend fun entryByServerId(profileId: String, serverId: String): PlaylistEntryEntity?
    @Query("SELECT * FROM playlist_entry WHERE local_playlist_id = :playlistId AND removed_at_ms IS NULL ORDER BY active_position_key ASC LIMIT :limit") suspend fun activeEntryList(playlistId: String, limit: Int): List<PlaylistEntryEntity>
}

@Dao
interface LocalAudioDao {
    @Upsert suspend fun upsertState(row: LocalAudioStateEntity)
    @Upsert suspend fun upsertDownloadIntent(row: DownloadIntentEntity)
    @Query("SELECT * FROM local_audio_state WHERE local_user_track_ref_id = :trackRefId ORDER BY updated_at_ms DESC LIMIT :limit") fun states(trackRefId: String, limit: Int): Flow<List<LocalAudioStateEntity>>
    @Query("SELECT * FROM local_audio_state WHERE local_audio_state_id = :localId") suspend fun state(localId: String): LocalAudioStateEntity?
    @Query("SELECT * FROM local_audio_state WHERE content_uri = :contentUri LIMIT 1") suspend fun stateByUri(contentUri: String): LocalAudioStateEntity?
    @Query("""SELECT a.* FROM local_audio_state a JOIN user_track_ref source ON source.local_user_track_ref_id=a.local_user_track_ref_id
        JOIN user_track_ref requested ON requested.local_user_track_ref_id=:trackRefId AND requested.server_profile_id=source.server_profile_id
        WHERE source.deleted_at_ms IS NULL AND requested.deleted_at_ms IS NULL AND source.local_user_track_ref_id != :trackRefId
          AND ((requested.server_recording_id IS NOT NULL AND requested.server_recording_id=source.server_recording_id)
            OR (requested.local_recording_id IS NOT NULL AND requested.local_recording_id=source.local_recording_id
              AND (source.server_recording_id IS NULL OR requested.server_recording_id IS NULL OR source.server_recording_id=requested.server_recording_id)))
        ORDER BY CASE a.status WHEN 'AVAILABLE' THEN 0 ELSE 1 END, a.updated_at_ms DESC LIMIT :limit""")
    suspend fun otherAudioForRecording(trackRefId: String, limit: Int): List<LocalAudioStateEntity>
    @Query("SELECT * FROM local_audio_state WHERE local_user_track_ref_id = :trackRefId ORDER BY CASE status WHEN 'AVAILABLE' THEN 0 ELSE 1 END, updated_at_ms DESC LIMIT :limit") suspend fun statesForPlayback(trackRefId: String, limit: Int): List<LocalAudioStateEntity>
    @Query("SELECT a.* FROM local_audio_state a JOIN user_track_ref u ON u.local_user_track_ref_id = a.local_user_track_ref_id WHERE u.server_profile_id = :profileId ORDER BY a.updated_at_ms DESC, a.local_audio_state_id ASC LIMIT :limit") fun statesForProfile(profileId: String, limit: Int): Flow<List<LocalAudioStateEntity>>
    @Query("SELECT * FROM download_intent WHERE download_intent_id = :intentId") suspend fun downloadIntent(intentId: String): DownloadIntentEntity?
    @Query("SELECT * FROM download_intent WHERE server_profile_id = :profileId AND download_intent_id IN (:ids) ORDER BY created_at_ms DESC, updated_at_ms DESC LIMIT 1")
    fun observeLatestDownloadIntent(profileId: String, ids: List<String>): Flow<DownloadIntentEntity?>
    @Query("SELECT * FROM download_intent WHERE server_profile_id = :profile AND local_user_track_ref_id IN (:refs) AND desired_storage_class IN ('USER_DOWNLOAD','PINNED') ORDER BY created_at_ms DESC, updated_at_ms DESC")
    fun collectionDownloads(profile: String, refs: List<String>): Flow<List<DownloadIntentEntity>>
    @Query("SELECT * FROM download_intent WHERE media3_download_id = :downloadId LIMIT 1") suspend fun downloadIntentByMedia3Id(downloadId: String): DownloadIntentEntity?
    @Query("SELECT * FROM download_intent ORDER BY created_at_ms ASC LIMIT :limit") suspend fun downloadIntents(limit: Int): List<DownloadIntentEntity>
    @Query("SELECT * FROM download_intent ORDER BY created_at_ms DESC LIMIT :limit") fun observeDownloadIntents(limit: Int): Flow<List<DownloadIntentEntity>>
    @Query("SELECT * FROM download_intent WHERE server_profile_id = :profileId AND state NOT IN ('CANCELLED','CANCELED') ORDER BY created_at_ms DESC LIMIT :limit") fun observeDownloadIntentsForProfile(profileId: String, limit: Int): Flow<List<DownloadIntentEntity>>
    @Query("SELECT * FROM download_intent WHERE server_profile_id IS NULL AND state NOT IN ('CANCELLED','CANCELED') ORDER BY created_at_ms DESC LIMIT :limit") fun observeStandaloneDownloadIntents(limit: Int): Flow<List<DownloadIntentEntity>>
    @Query("SELECT * FROM download_intent WHERE local_user_track_ref_id = :trackRefId ORDER BY created_at_ms DESC LIMIT :limit") suspend fun downloadIntentsForTrack(trackRefId: String, limit: Int): List<DownloadIntentEntity>
    @Query("""SELECT EXISTS (SELECT 1 FROM download_intent
        WHERE local_user_track_ref_id = :trackRefId AND server_profile_id = :profileId AND state = 'COMPLETED')""")
    fun observeDownloadedTrack(trackRefId: String, profileId: String): Flow<Boolean>
    @Query("SELECT * FROM local_audio_state WHERE storage_class IN (:storageClasses) AND status = 'AVAILABLE' ORDER BY last_accessed_at_ms ASC, created_at_ms ASC LIMIT :limit") suspend fun evictionCandidates(storageClasses: List<String>, limit: Int): List<LocalAudioStateEntity>
}

@Dao
interface QueueDao {
    @Upsert suspend fun upsertSnapshot(row: QueueSnapshotEntity)
    @Upsert suspend fun upsertEntries(rows: List<QueueEntryEntity>)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertSnapshot(row: QueueSnapshotEntity)
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertEntries(rows: List<QueueEntryEntity>)
    @Query("SELECT * FROM queue_snapshot WHERE active_slot = 'ACTIVE' LIMIT 1") fun activeSnapshot(): Flow<QueueSnapshotEntity?>
    @Query("SELECT e.* FROM queue_entry e JOIN queue_snapshot s ON s.queue_snapshot_id = e.queue_snapshot_id WHERE s.active_slot = 'ACTIVE' ORDER BY e.position ASC LIMIT :limit") fun activeEntries(limit: Int): Flow<List<QueueEntryEntity>>
    @Query("SELECT * FROM queue_snapshot WHERE active_slot = 'ACTIVE' LIMIT 1") suspend fun activeSnapshotOnce(): QueueSnapshotEntity?
    @Query("""
        SELECT s.* FROM queue_snapshot s JOIN queue_entry e ON e.queue_snapshot_id = s.queue_snapshot_id
        WHERE s.active_slot = 'ACTIVE' AND e.queue_entry_id = :entryId
    """)
    suspend fun activeSnapshotForEntry(entryId: String): QueueSnapshotEntity?
    @Query("""
        SELECT * FROM queue_snapshot WHERE active_slot IS NULL AND active_listening_event_id IS NOT NULL
            AND (:liveEventId IS NULL OR active_listening_event_id <> :liveEventId)
        ORDER BY updated_at_ms ASC LIMIT :limit
    """)
    suspend fun inactiveSnapshotsWithActiveSessions(limit: Int, liveEventId: String? = null): List<QueueSnapshotEntity>

    // activateQueue retires the previous snapshot at the new queue's creation time. Keep that
    // boundary for selection rollback and unsent waves. Room snapshots can be reactivated by ID.
    // Recheck the restored queue in the DELETE itself. Only its retired peer's entries cascade.
    @Query("""
        DELETE FROM queue_snapshot WHERE queue_snapshot_id = (
            SELECT retired.queue_snapshot_id
            FROM queue_snapshot retired JOIN queue_snapshot playing
                ON playing.queue_snapshot_id = :restoredId AND playing.active_slot = 'ACTIVE'
                AND playing.is_active = 1 AND playing.server_profile_id IS retired.server_profile_id
            WHERE retired.active_slot IS NULL AND retired.is_active = 0
                AND retired.queue_type IN ('USER', 'LIBRARY', 'SEARCH', 'PLAYLIST')
                AND retired.updated_at_ms < playing.created_at_ms
                AND retired.active_listening_event_id IS NULL AND retired.active_session_started_at_ms IS NULL
                AND retired.queue_snapshot_id NOT IN (
                    SELECT room_return_snapshot_id FROM queue_snapshot WHERE room_return_snapshot_id IS NOT NULL
                )
                AND retired.queue_snapshot_id NOT IN (SELECT queue_snapshot_id FROM wave_question)
            ORDER BY retired.updated_at_ms, retired.queue_snapshot_id LIMIT 1
        )
    """)
    suspend fun deleteObsoleteQueue(restoredId: String): Int

    @Query("SELECT * FROM queue_snapshot WHERE queue_snapshot_id = :snapshotId") suspend fun snapshot(snapshotId: String): QueueSnapshotEntity?
    @Query("SELECT * FROM queue_entry WHERE queue_entry_id = :entryId") suspend fun entry(entryId: String): QueueEntryEntity?
    @Query("SELECT * FROM queue_entry WHERE queue_snapshot_id = :snapshotId ORDER BY position ASC LIMIT :limit") suspend fun entries(snapshotId: String, limit: Int): List<QueueEntryEntity>
    @Query("""
        SELECT DISTINCT u.server_recording_id FROM queue_entry e
        JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
        WHERE e.queue_snapshot_id = :snapshotId AND u.server_profile_id = :profileId
          AND u.server_recording_id IS NOT NULL
        ORDER BY u.server_recording_id
        LIMIT :limit
    """)
    suspend fun recordingIds(snapshotId: String, profileId: String, limit: Int): List<String>

    @Query("DELETE FROM queue_entry WHERE queue_snapshot_id = :snapshotId") suspend fun deleteEntriesForSnapshot(snapshotId: String): Int
    @Query("UPDATE queue_snapshot SET queue_type = :queueType, source_context_id = :sourceContextId, updated_at_ms = :nowMs WHERE queue_snapshot_id = :snapshotId AND active_slot = 'ACTIVE'")
    suspend fun promoteActiveSnapshot(snapshotId: String, queueType: String, sourceContextId: String?, nowMs: Long): Int
    @Query("UPDATE queue_snapshot SET is_active = 0, active_slot = NULL, updated_at_ms = :nowMs WHERE active_slot = 'ACTIVE' AND queue_snapshot_id != :exceptSnapshotId") suspend fun deactivateOtherSnapshots(exceptSnapshotId: String, nowMs: Long): Int
    @Query("UPDATE queue_snapshot SET current_entry_id = :entryId, current_position_ms = :positionMs, shuffle_mode = :shuffleMode, repeat_mode = :repeatMode, seed = :seed, active_listening_event_id = :listeningEventId, active_session_started_at_ms = :startedAtMs, active_session_start_position_ms = :startPositionMs, active_session_observed_played_ms = :observedPlayedMs, active_session_user_id = :sessionUserId, active_session_device_id = :sessionDeviceId, active_session_server_profile_id = :sessionServerProfileId, updated_at_ms = :nowMs WHERE queue_snapshot_id = :snapshotId")
    suspend fun checkpoint(
        snapshotId: String,
        entryId: String?,
        positionMs: Long,
        shuffleMode: String,
        repeatMode: String,
        seed: Long?,
        listeningEventId: String?,
        startedAtMs: Long?,
        startPositionMs: Long?,
        observedPlayedMs: Long?,
        sessionUserId: String?,
        sessionDeviceId: String?,
        sessionServerProfileId: String?,
        nowMs: Long,
    ): Int
    @Query("""UPDATE queue_snapshot SET active_listen_excluded_from_taste = 0,
        active_wave_metadata_revision = :revision, updated_at_ms = :nowMs
        WHERE queue_snapshot_id = :snapshotId AND active_slot = 'ACTIVE'""")
    suspend fun beginActiveListenTasteExclusion(snapshotId: String, nowMs: Long, revision: Long?): Int
    @Query("""
        UPDATE queue_snapshot
        SET current_entry_id = :entryId, current_position_ms = :positionMs, shuffle_mode = :shuffleMode,
            repeat_mode = :repeatMode, seed = :seed, updated_at_ms = :nowMs
        WHERE queue_snapshot_id = :snapshotId AND active_slot = 'ACTIVE' AND active_listening_event_id IS NULL
          AND EXISTS (SELECT 1 FROM queue_entry WHERE queue_snapshot_id = :snapshotId AND queue_entry_id = :entryId)
    """)
    suspend fun selectIdleEntry(
        snapshotId: String, entryId: String, positionMs: Long, shuffleMode: String,
        repeatMode: String, seed: Long?, nowMs: Long,
    )
    @Query("UPDATE queue_snapshot SET active_listen_excluded_from_taste = :excluded, updated_at_ms = :nowMs WHERE queue_snapshot_id = :snapshotId AND active_slot = 'ACTIVE' AND current_entry_id = :entryId AND active_listening_event_id = :eventId")
    suspend fun setActiveListenTasteExclusion(snapshotId: String, entryId: String, eventId: String, excluded: Boolean, nowMs: Long): Int
    @Query("UPDATE queue_snapshot SET session_excluded_from_taste = :excluded, updated_at_ms = :nowMs WHERE queue_snapshot_id = :snapshotId AND active_slot = 'ACTIVE'")
    suspend fun setSessionTasteExclusion(snapshotId: String, excluded: Boolean, nowMs: Long): Int
    @Query("UPDATE queue_snapshot SET current_entry_id = :entryId, current_position_ms = :positionMs, active_listening_event_id = NULL, active_session_started_at_ms = NULL, active_session_start_position_ms = NULL, active_session_observed_played_ms = NULL, active_session_user_id = NULL, active_session_device_id = NULL, active_session_server_profile_id = NULL, active_listen_excluded_from_taste = 0, updated_at_ms = :nowMs WHERE queue_snapshot_id = :snapshotId AND active_listening_event_id = :eventId")
    suspend fun clearFinalizedSession(snapshotId: String, eventId: String, entryId: String, positionMs: Long, nowMs: Long): Int
}

@Dao
interface WaveDao {
    @Upsert suspend fun upsertRoom(row: app.autplay.data.local.entity.WaveRoomEntity)
    @Upsert suspend fun upsertPreflight(rows: List<app.autplay.data.local.entity.WavePreflightEntity>)
    @Upsert suspend fun upsertQueue(rows: List<app.autplay.data.local.entity.WaveQueueProjectionEntity>)
    @Query("SELECT * FROM wave_room WHERE room_id = :roomId") suspend fun room(roomId: String): app.autplay.data.local.entity.WaveRoomEntity?
    @Query("UPDATE wave_room SET last_sequence = :sequence, updated_at_ms = :nowMs WHERE room_id = :roomId AND last_sequence < :sequence") suspend fun advanceSequence(roomId: String, sequence: Long, nowMs: Long): Int
    @Query("SELECT * FROM wave_preflight WHERE room_id = :roomId ORDER BY queue_entry_id") suspend fun preflight(roomId: String): List<app.autplay.data.local.entity.WavePreflightEntity>
    @Query("SELECT * FROM wave_queue_projection WHERE room_id = :roomId AND sequence = :sequence ORDER BY position LIMIT :limit") suspend fun queue(roomId: String, sequence: Long, limit: Int): List<app.autplay.data.local.entity.WaveQueueProjectionEntity>
    @Query("DELETE FROM wave_queue_projection WHERE room_id = :roomId") suspend fun clearQueue(roomId: String): Int
    @Query("DELETE FROM wave_preflight WHERE room_id = :roomId") suspend fun clearPreflight(roomId: String): Int

    /** Snapshot replacement is atomic; no partial shared queue is observable. */
    @Transaction
    suspend fun replaceSnapshot(
        room: app.autplay.data.local.entity.WaveRoomEntity,
        preflight: List<app.autplay.data.local.entity.WavePreflightEntity>,
        queue: List<app.autplay.data.local.entity.WaveQueueProjectionEntity>,
    ) {
        clearQueue(room.roomId)
        clearPreflight(room.roomId)
        upsertRoom(room)
        upsertPreflight(preflight)
        upsertQueue(queue)
    }
}

@Dao
interface GuestRoomDao {
    @Upsert
    suspend fun upsert(row: app.autplay.data.local.entity.GuestRoomProjectionEntity)

    @Upsert
    suspend fun upsertPreflight(rows: List<app.autplay.data.local.entity.GuestWavePreflightEntity>)

    @Upsert
    suspend fun upsertQueue(rows: List<app.autplay.data.local.entity.GuestWaveQueueProjectionEntity>)

    @Query("SELECT * FROM guest_room_projection WHERE state = 'ACTIVE' ORDER BY updated_at_ms DESC LIMIT 1")
    fun observeActive(): Flow<app.autplay.data.local.entity.GuestRoomProjectionEntity?>

    @Query("SELECT * FROM guest_room_projection WHERE room_id = :roomId ORDER BY updated_at_ms DESC LIMIT 1")
    suspend fun room(roomId: String): app.autplay.data.local.entity.GuestRoomProjectionEntity?

    @Query("SELECT * FROM guest_room_projection WHERE guest_session_id = :guestSessionId")
    suspend fun session(guestSessionId: String): app.autplay.data.local.entity.GuestRoomProjectionEntity?

    @Query("UPDATE guest_room_projection SET state = :state, updated_at_ms = :nowMs WHERE guest_session_id = :guestSessionId")
    suspend fun markState(guestSessionId: String, state: String, nowMs: Long): Int

    @Query("UPDATE guest_room_projection SET last_sequence = :sequence, room_epoch = :roomEpoch, updated_at_ms = :nowMs WHERE guest_session_id = :guestSessionId AND last_sequence < :sequence")
    suspend fun advance(guestSessionId: String, roomEpoch: String, sequence: Long, nowMs: Long): Int

    @Query("SELECT * FROM guest_wave_preflight WHERE guest_session_id = :guestSessionId ORDER BY queue_entry_id")
    suspend fun preflight(guestSessionId: String): List<app.autplay.data.local.entity.GuestWavePreflightEntity>

    @Query("SELECT * FROM guest_wave_queue_projection WHERE guest_session_id = :guestSessionId AND sequence = :sequence ORDER BY position LIMIT :limit")
    suspend fun queue(guestSessionId: String, sequence: Long, limit: Int): List<app.autplay.data.local.entity.GuestWaveQueueProjectionEntity>

    @Query("DELETE FROM guest_wave_queue_projection WHERE guest_session_id = :guestSessionId")
    suspend fun clearQueue(guestSessionId: String): Int

    @Query("DELETE FROM guest_wave_preflight WHERE guest_session_id = :guestSessionId")
    suspend fun clearPreflight(guestSessionId: String): Int

    @Query("UPDATE guest_room_projection SET state = 'PROCESS_RESTART_REQUIRED', updated_at_ms = :nowMs WHERE state = 'ACTIVE'")
    suspend fun retireProcessLostAuthority(nowMs: Long): Int

    @Query("DELETE FROM guest_room_projection WHERE state != 'ACTIVE' AND updated_at_ms <= :cutoffMs")
    suspend fun deleteTerminalBefore(cutoffMs: Long): Int

    /** Guest snapshot replacement is atomic and never touches account-bound `wave_*` tables. */
    @Transaction
    suspend fun replaceSnapshot(
        room: app.autplay.data.local.entity.GuestRoomProjectionEntity,
        preflight: List<app.autplay.data.local.entity.GuestWavePreflightEntity>,
        queue: List<app.autplay.data.local.entity.GuestWaveQueueProjectionEntity>,
    ) {
        clearQueue(room.guestSessionId)
        clearPreflight(room.guestSessionId)
        upsert(room)
        upsertPreflight(preflight)
        upsertQueue(queue)
    }
}

data class ActivityListen(
    val eventId: String,
    val refId: String,
    val sessionId: String,
    val activity: String,
    val reason: String,
    val startedAtMs: Long,
    val playedMs: Long,
    val durationMs: Long?,
)

@Dao
interface HistoryDao {

    // A materialized standalone listen can have two IDs. Use its account alias for deduplication
    // and prefer a native track binding over a portable key. A private copy vetoes both paths.
    // Unary + on the outer profile check lets SQLite use the four indexed identity lookups
    // instead of scanning the entire profile for every portable listen.
    @Query("""
        WITH local_history AS (
            SELECT listening_event_id, local_user_track_ref_id, wave_session_id, wave_activity_id, wave_end_reason,
                started_at_ms, played_ms, track_duration_ms, excluded_from_taste
            FROM listening_event WHERE server_profile_id=:profile AND started_at_ms BETWEEN :since AND :now
            UNION ALL
            SELECT listening_event_id, local_user_track_ref_id, wave_session_id, wave_activity_id, wave_end_reason,
                started_at_ms, played_ms, track_duration_ms, 0
            FROM recommendation_listen WHERE server_profile_id=:profile AND started_at_ms BETWEEN :since AND :now
                AND wave_activity_id IS NOT NULL
        ), portable AS (
            SELECT coalesce(original.record_id,r.record_id) AS record_id, r.document_json AS doc, r.wave_started_at_ms,
                json_extract(r.document_json,'$.track_key') AS track_key
            FROM portable_account_scope s JOIN portable_account_record r ON r.account_id=s.account_id
            LEFT JOIN local_mutation_outbox o ON o.materialized_event_id=r.record_id
            LEFT JOIN portable_listening_alias original ON original.account_id=s.account_id AND original.event_id=o.local_change_id
            WHERE s.profile_id=:profile AND r.kind='LISTENING' AND r.wave_started_at_ms BETWEEN :since AND :now
        ), account_preferences AS (
            SELECT json_extract(r.document_json,'$.track_key') AS track_key,
                json_extract(r.document_json,'$.excluded_from_taste') AS excluded,
                json_extract(r.document_json,'$.updated_at_ms') AS changed,
                row_number() OVER (PARTITION BY json_extract(r.document_json,'$.track_key')
                    ORDER BY json_extract(r.document_json,'$.updated_at_ms') DESC, r.content_hash DESC) AS priority
            FROM portable_account_scope s JOIN portable_account_record r ON r.account_id=s.account_id
            WHERE s.profile_id=:profile AND r.kind='PREFERENCE'
        ), exclusions AS (
            SELECT track_key, max(changed) AS changed
            FROM account_preferences WHERE priority=1 AND excluded=1 GROUP BY track_key
        ), copies AS (
            SELECT coalesce(a.record_id,b.record_id,l.listening_event_id) AS eventId, l.local_user_track_ref_id AS refId,
                l.wave_session_id AS sessionId, l.wave_activity_id AS activity, l.wave_end_reason AS reason,
                l.started_at_ms AS startedAtMs, l.played_ms AS playedMs, l.track_duration_ms AS durationMs,
                l.excluded_from_taste OR coalesce(json_extract(r.document_json,'$.excluded_from_taste'),0) AS excluded,
                0 AS portableCopy, coalesce(json_extract(r.document_json,'$.track_key'), t.server_recording_id,
                    t.server_user_track_ref_id, t.local_recording_id, l.local_user_track_ref_id) AS trackKey
            FROM local_history l
            LEFT JOIN user_track_ref t ON t.server_profile_id=:profile AND t.local_user_track_ref_id=l.local_user_track_ref_id
            LEFT JOIN portable_account_scope s ON s.profile_id=:profile
            LEFT JOIN local_mutation_outbox o ON o.local_change_id=l.listening_event_id
            LEFT JOIN portable_listening_alias a ON a.account_id=s.account_id AND a.event_id=l.listening_event_id
            LEFT JOIN portable_listening_alias b ON b.account_id=s.account_id AND b.event_id=o.materialized_event_id
            LEFT JOIN portable_account_record r ON r.account_id=s.account_id AND r.record_id=coalesce(a.record_id,b.record_id)
            WHERE l.wave_activity_id IS NOT NULL OR l.excluded_from_taste=1
            UNION ALL
            SELECT w.record_id, coalesce(u.local_user_track_ref_id,''), json_extract(w.doc,'$.wave_activity.session_id'),
                json_extract(w.doc,'$.wave_activity.id'), json_extract(w.doc,'$.wave_activity.end_reason'),
                w.wave_started_at_ms, json_extract(w.doc,'$.played_ms'), json_extract(w.doc,'$.duration_ms'),
                json_extract(w.doc,'$.excluded_from_taste'), 1, w.track_key
            FROM portable w LEFT JOIN user_track_ref u ON +u.server_profile_id=:profile AND u.deleted_at_ms IS NULL
                AND (u.server_recording_id=w.track_key OR (u.server_profile_id=:profile AND u.server_user_track_ref_id=w.track_key)
                    OR u.local_recording_id=w.track_key OR u.local_user_track_ref_id=w.track_key)
        ), ranked AS (
            SELECT c.*, row_number() OVER (PARTITION BY eventId ORDER BY portableCopy,refId) AS priority,
                max(c.excluded OR coalesce(p.excluded_from_taste,0)
                    OR coalesce(ap.changed>=coalesce(p.updated_at_ms,0),0))
                    OVER (PARTITION BY eventId) AS privateEvent
            FROM copies c LEFT JOIN user_track_preference p
                ON p.server_profile_id=:profile AND p.local_user_track_ref_id=c.refId
            LEFT JOIN exclusions ap ON ap.track_key=c.trackKey
        )
        SELECT eventId, refId, sessionId, activity, reason, startedAtMs, playedMs, durationMs
        FROM ranked WHERE priority=1 AND privateEvent=0 AND sessionId IS NOT NULL AND reason IS NOT NULL
            AND activity IS NOT NULL AND (:activity IS NULL OR activity=:activity)
        ORDER BY startedAtMs DESC, eventId LIMIT 10000
    """)
    suspend fun activityListens(profile: String, since: Long, now: Long, activity: String?): List<ActivityListen>

    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(event: ListeningEventEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertOnce(event: ListeningEventEntity): Long
    @Upsert suspend fun upsert(event: ListeningEventEntity)
    @Query("SELECT * FROM listening_event WHERE listening_event_id = :eventId") suspend fun event(eventId: String): ListeningEventEntity?
    @Query("SELECT * FROM listening_event WHERE listening_event_id = :eventId AND server_profile_id = :profileId") suspend fun event(profileId: String, eventId: String): ListeningEventEntity?
    @Query("SELECT * FROM listening_event ORDER BY started_at_ms DESC LIMIT :limit") fun recent(limit: Int): Flow<List<ListeningEventEntity>>
    @Query("SELECT * FROM listening_event WHERE server_profile_id = :profileId ORDER BY started_at_ms DESC LIMIT :limit") fun recentForProfile(profileId: String, limit: Int): Flow<List<ListeningEventEntity>>
    @Query("SELECT * FROM listening_event WHERE server_profile_id = 'legacy-unscoped' ORDER BY started_at_ms DESC LIMIT :limit") fun recentLegacy(limit: Int): Flow<List<ListeningEventEntity>>
    @Query("SELECT e.listening_event_id AS listeningEventId, e.local_user_track_ref_id AS localUserTrackRefId, u.raw_title AS title, u.raw_artist AS artist, e.started_at_ms AS startedAtMs, e.played_ms AS playedMs, e.track_duration_ms AS trackDurationMs, e.completion_ratio AS completionRatio, e.event_origin AS eventOrigin, e.context AS context, e.excluded_from_taste AS excludedFromTaste FROM listening_event e JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id WHERE e.server_profile_id = :profileId ORDER BY e.started_at_ms DESC, e.listening_event_id DESC LIMIT :limit")
    suspend fun presentationFirstPage(profileId: String, limit: Int): List<HistoryPresentationRow>
    @Query("SELECT e.listening_event_id AS listeningEventId, e.local_user_track_ref_id AS localUserTrackRefId, u.raw_title AS title, u.raw_artist AS artist, e.started_at_ms AS startedAtMs, e.played_ms AS playedMs, e.track_duration_ms AS trackDurationMs, e.completion_ratio AS completionRatio, e.event_origin AS eventOrigin, e.context AS context, e.excluded_from_taste AS excludedFromTaste FROM listening_event e JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id WHERE e.server_profile_id = :profileId AND (e.started_at_ms < :beforeStartedAtMs OR (e.started_at_ms = :beforeStartedAtMs AND e.listening_event_id < :beforeEventId)) ORDER BY e.started_at_ms DESC, e.listening_event_id DESC LIMIT :limit")
    suspend fun presentationNextPage(profileId: String, beforeStartedAtMs: Long, beforeEventId: String, limit: Int): List<HistoryPresentationRow>

    /** One row per account record, plus device listens that have no account alias yet. */
    @Query("""
        WITH history AS (
            SELECT r.record_id AS listeningEventId,
                (SELECT u.local_user_track_ref_id
                 FROM portable_listening_alias a
                 JOIN listening_event e ON e.listening_event_id = a.event_id AND e.server_profile_id = :profileId
                 JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
                     AND u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
                 WHERE a.account_id = r.account_id AND a.record_id = r.record_id
                 ORDER BY a.event_id LIMIT 1) AS localUserTrackRefId,
                CAST(json_extract(r.document_json, '$.track_key') AS TEXT) AS trackKey,
                CAST(json_extract(r.document_json, '$.title') AS TEXT) AS title,
                CAST(json_extract(r.document_json, '$.artist') AS TEXT) AS artist,
                CAST(json_extract(r.document_json, '$.started_at_ms') AS INTEGER) AS startedAtMs,
                CAST(json_extract(r.document_json, '$.played_ms') AS INTEGER) AS playedMs,
                CAST(json_extract(r.document_json, '$.duration_ms') AS INTEGER) AS trackDurationMs,
                NULL AS completionRatio,
                CAST(json_extract(r.document_json, '$.excluded_from_taste') AS INTEGER) AS excludedFromTaste
            FROM portable_account_record r
            WHERE r.account_id = :accountId AND r.kind = 'LISTENING'
            UNION ALL
            SELECT e.listening_event_id, u.local_user_track_ref_id, NULL, u.raw_title, u.raw_artist,
                e.started_at_ms, e.played_ms, e.track_duration_ms, e.completion_ratio, e.excluded_from_taste
            FROM listening_event e
            LEFT JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
                AND u.server_profile_id = e.server_profile_id
            LEFT JOIN local_mutation_outbox o ON o.local_change_id = e.listening_event_id
            WHERE e.server_profile_id = :profileId AND NOT EXISTS (
                SELECT 1 FROM portable_listening_alias a
                WHERE a.account_id = :accountId
                  AND a.event_id IN (e.listening_event_id, o.materialized_event_id)
            )
        )
        SELECT * FROM (
            SELECT * FROM history ORDER BY startedAtMs DESC, listeningEventId DESC LIMIT 100
        )
        WHERE :beforeStartedAtMs IS NULL OR startedAtMs < :beforeStartedAtMs
            OR (startedAtMs = :beforeStartedAtMs AND listeningEventId < :beforeEventId)
        ORDER BY startedAtMs DESC, listeningEventId DESC
        LIMIT :limit
    """)
    suspend fun accountPresentationPage(
        accountId: String,
        profileId: String,
        beforeStartedAtMs: Long?,
        beforeEventId: String?,
        limit: Int,
    ): List<AccountHistoryPresentationRow>

    @Query("""
        UPDATE listening_track_totals SET play_session_count=play_session_count-1, listened_ms=listened_ms-:playedMs
        WHERE server_profile_id='legacy-unscoped' AND local_user_track_ref_id=:track AND server_recording_key=:recording
          AND play_session_count>0 AND listened_ms>=:playedMs
    """)
    suspend fun removeCompactedStandaloneListen(track: String, recording: String, playedMs: Long): Int

    @Query("""
        DELETE FROM listening_track_totals WHERE server_profile_id='legacy-unscoped' AND local_user_track_ref_id=:track
          AND server_recording_key=:recording AND play_session_count=0
    """)
    suspend fun removeEmptyStandaloneTotals(track: String, recording: String)

    @Query("""
        INSERT INTO listening_track_totals (server_profile_id, local_user_track_ref_id, server_recording_key,
            play_session_count, listened_ms, last_started_at_ms)
        VALUES (:profile, :track, :recording, 1, :playedMs, :startedAtMs)
        ON CONFLICT(server_profile_id, local_user_track_ref_id, server_recording_key) DO UPDATE SET
            play_session_count=play_session_count+1, listened_ms=listened_ms+excluded.listened_ms,
            last_started_at_ms=max(last_started_at_ms, excluded.last_started_at_ms)
    """)
    suspend fun addCompactedListen(profile: String, track: String, recording: String, playedMs: Long, startedAtMs: Long)

    @Query("""
        UPDATE recommendation_listen SET server_profile_id=:profile
        WHERE server_profile_id='legacy-unscoped' AND listening_event_id=:eventId AND started_at_ms > :now - 2592000000
    """)
    suspend fun moveCompactedRecommendation(eventId: String, profile: String, now: Long)

    @Insert
    suspend fun insertMomentReleaseListen(listen: MomentReleaseListen)

    @Query("DELETE FROM moment_release_listen WHERE server_profile_id=:profile AND started_at_ms < :now - 2592000000")
    suspend fun expireMomentReleaseListens(profile: String, now: Long)

    @Query("""UPDATE moment_release_listen SET server_profile_id=:profile
        WHERE server_profile_id='legacy-unscoped' AND listening_event_id=:eventId AND started_at_ms >= :now - 2592000000""")
    suspend fun moveMomentReleaseListen(eventId: String, profile: String, now: Long)

    /** Includes every retained playback outcome, even when its track is removed from the library. */
    @Query(OWNER_LISTENS + "SELECT COALESCE(SUM(played_ms), 0) FROM owner_listens")
    suspend fun ownerListenedMs(profileId: String, throughInclusiveMs: Long): Long

    @Query(
        OWNER_LISTENS + """
        SELECT CASE
                   WHEN u.server_recording_id IS NOT NULL THEN 'server:' || u.server_recording_id
                   WHEN e.server_recording_id IS NOT NULL THEN 'server:' || e.server_recording_id
                   WHEN u.local_recording_id IS NOT NULL THEN 'local:' || u.local_recording_id
                   ELSE 'track:' || e.local_user_track_ref_id
               END AS identity_key,
               MAX(NULLIF(TRIM(u.raw_title), '')) AS title,
               MAX(NULLIF(TRIM(u.raw_artist), '')) AS artist_name,
               SUM(e.plays) AS play_session_count,
               SUM(e.played_ms) AS listened_ms
        FROM owner_listens e
        JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
                             AND u.server_profile_id = e.server_profile_id
        GROUP BY identity_key
        ORDER BY play_session_count DESC, listened_ms DESC, identity_key ASC
        LIMIT :limit
        """,
    )
    suspend fun ownerTopTracksSnapshot(profileId: String, throughInclusiveMs: Long, limit: Int): List<OwnerTopTrackProjection>

    @Query(OWNER_TOP_ARTISTS)
    suspend fun ownerTopArtistsSnapshot(profileId: String, throughInclusiveMs: Long, limit: Int): List<OwnerTopArtistProjection>

    @Query(OWNER_LISTENS + """
        SELECT trim(u.raw_artist) AS artist, sum(e.played_ms) AS listenedMs FROM owner_listens e
        JOIN user_track_ref u ON u.local_user_track_ref_id=e.local_user_track_ref_id
            AND u.server_profile_id=e.server_profile_id
        WHERE nullif(trim(u.raw_artist),'') IS NOT NULL GROUP BY trim(u.raw_artist)
    """)
    suspend fun releaseArtistTotals(profileId: String, throughInclusiveMs: Long): List<ArtistListeningTotal>

    @Query("""
        WITH owner_listens AS (
            SELECT server_profile_id, local_user_track_ref_id, 1 AS plays, played_ms
            FROM listening_event
            WHERE server_profile_id = :profileId AND played_ms > 0
                AND started_at_ms BETWEEN :currentStart AND :throughInclusiveMs
        )
    """ + ARTIST_LISTEN_TOTALS + " ORDER BY listened_ms DESC, artist_name ASC LIMIT :limit")
    fun observeTopArtists(profileId: String, currentStart: Long, throughInclusiveMs: Long,
                          limit: Int): Flow<List<OwnerTopArtistProjection>>

    @Query("""
        WITH recent AS (
            SELECT nullif(trim(u.raw_artist), '') AS artist_name, e.started_at_ms, e.played_ms
            FROM listening_event e JOIN user_track_ref u ON u.local_user_track_ref_id=e.local_user_track_ref_id
                AND u.server_profile_id=e.server_profile_id
            WHERE e.server_profile_id=:profileId AND e.played_ms>0
                AND e.started_at_ms BETWEEN :previousStart AND :through
        )
        SELECT artist_name, count(*) AS play_session_count, sum(played_ms) AS listened_ms,
            sum(CASE WHEN started_at_ms>=:currentStart THEN played_ms ELSE -played_ms END) AS change_ms
        FROM recent WHERE artist_name IS NOT NULL AND EXISTS (SELECT 1 FROM recent WHERE started_at_ms<:currentStart)
        GROUP BY artist_name HAVING count(*)>=3
    """)
    fun observeArtistChanges(profileId: String, through: Long, currentStart: Long, previousStart: Long):
        Flow<List<app.autplay.data.local.PortableTopArtist>>

    /** Page by stable track identity, not event count; no archive horizon or top-track cutoff. */
    @Query(
        OWNER_LISTENS + """
        SELECT e.local_user_track_ref_id AS local_track_ref_id, SUM(e.played_ms) AS listened_ms,
               SUM(e.plays) AS play_session_count, m.payload_json
        FROM owner_listens e
        JOIN track_metadata_projection m ON m.local_user_track_ref_id = e.local_user_track_ref_id
                                        AND m.server_profile_id = e.server_profile_id
        WHERE e.local_user_track_ref_id > :afterTrackId
        GROUP BY e.local_user_track_ref_id
        ORDER BY e.local_user_track_ref_id ASC
        LIMIT :limit
        """,
    )
    suspend fun ownerGenreSourcesPage(profileId: String, throughInclusiveMs: Long, afterTrackId: String, limit: Int): List<OwnerGenreSourceProjection>

}

private const val OWNER_LISTENS = """
    WITH owner_listens AS (
        SELECT server_profile_id, local_user_track_ref_id, server_recording_id, 1 AS plays, played_ms
        FROM listening_event
        WHERE server_profile_id = :profileId AND started_at_ms <= :throughInclusiveMs AND played_ms > 0
        UNION ALL
        SELECT server_profile_id, local_user_track_ref_id, nullif(server_recording_key, ''), play_session_count, listened_ms
        FROM listening_track_totals
        WHERE server_profile_id = :profileId AND last_started_at_ms <= :throughInclusiveMs AND play_session_count > 0
    )
"""

private const val ARTIST_LISTEN_TOTALS = """
    SELECT TRIM(u.raw_artist) AS artist_name, SUM(e.plays) AS play_session_count, SUM(e.played_ms) AS listened_ms,
           MIN(CASE WHEN u.server_user_track_ref_id IS NOT NULL AND u.deleted_at_ms IS NULL AND json_valid(m.payload_json) THEN
               CASE WHEN json_type(m.payload_json, '$.catalog_artist_image_v1') = 'object'
                    THEN e.local_user_track_ref_id END END) AS portrait_track_id,
           MIN(CASE WHEN u.deleted_at_ms IS NULL THEN e.local_user_track_ref_id END) AS representative_track_id
    FROM owner_listens e
    JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
                         AND u.server_profile_id = e.server_profile_id
    LEFT JOIN track_metadata_projection m ON m.server_profile_id = u.server_profile_id
                                         AND m.local_user_track_ref_id = u.local_user_track_ref_id
    WHERE NULLIF(TRIM(u.raw_artist), '') IS NOT NULL
    GROUP BY TRIM(u.raw_artist)
"""
private const val OWNER_TOP_ARTISTS = OWNER_LISTENS + ARTIST_LISTEN_TOTALS + """
    ORDER BY play_session_count DESC, listened_ms DESC, artist_name ASC
    LIMIT :limit
"""

data class AccountHistoryPresentationRow(
    val listeningEventId: String,
    val localUserTrackRefId: String?,
    val trackKey: String?,
    val title: String?,
    val artist: String?,
    val startedAtMs: Long,
    val playedMs: Long,
    val trackDurationMs: Long?,
    val completionRatio: Double?,
    val excludedFromTaste: Boolean,
)

data class HistoryPresentationRow(
    val listeningEventId: String,
    val localUserTrackRefId: String,
    val title: String?,
    val artist: String?,
    val startedAtMs: Long,
    val playedMs: Long,
    val trackDurationMs: Long?,
    val completionRatio: Double?,
    val eventOrigin: String,
    val context: String,
    val excludedFromTaste: Boolean,
)

data class OwnerGenreSourceProjection(
    @androidx.room3.ColumnInfo(name = "local_track_ref_id") val localTrackRefId: String,
    @androidx.room3.ColumnInfo(name = "listened_ms") val listenedMs: Long,
    @androidx.room3.ColumnInfo(name = "play_session_count") val playSessionCount: Long,
    @androidx.room3.ColumnInfo(name = "payload_json") val payloadJson: String,
)

data class OwnerTopTrackProjection(
    @androidx.room3.ColumnInfo(name = "identity_key") val identityKey: String,
    val title: String?,
    @androidx.room3.ColumnInfo(name = "artist_name") val artistName: String?,
    @androidx.room3.ColumnInfo(name = "play_session_count") val playSessionCount: Long,
    @androidx.room3.ColumnInfo(name = "listened_ms") val listenedMs: Long,
)

data class ArtistListeningTotal(val artist: String, val listenedMs: Long)

data class OwnerTopArtistProjection(
    @androidx.room3.ColumnInfo(name = "artist_name") val artistName: String?,
    @androidx.room3.ColumnInfo(name = "play_session_count") val playSessionCount: Long,
    @androidx.room3.ColumnInfo(name = "listened_ms") val listenedMs: Long,
    @androidx.room3.ColumnInfo(name = "portrait_track_id") val portraitTrackId: String?,
    @androidx.room3.ColumnInfo(name = "representative_track_id") val representativeTrackId: String?,
)

data class CollectionWaveCandidate(val trackRefId: String, val localAudio: Boolean)

@Dao
interface JournalDao {
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insert(event: OfflineJournalEventEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLineage(lineage: JournalLineageEntity): Long

    @Query("SELECT * FROM journal_lineage WHERE lineage_id = :lineageId")
    suspend fun lineageById(lineageId: String): JournalLineageEntity?

    @Query("SELECT * FROM journal_lineage WHERE device_id = :deviceId")
    suspend fun lineageByDeviceId(deviceId: String): JournalLineageEntity?

    @Query("SELECT * FROM journal_lineage WHERE journal_epoch = :journalEpoch")
    suspend fun lineageByJournalEpoch(journalEpoch: String): JournalLineageEntity?

    @Query("SELECT * FROM journal_lineage WHERE user_id = :userId AND device_id = :deviceId AND journal_epoch = :journalEpoch")
    suspend fun lineageByBinding(userId: String, deviceId: String, journalEpoch: String): JournalLineageEntity?

    @Query("SELECT count(*) FROM journal_lineage")
    suspend fun countLineages(): Int

    @Query("UPDATE journal_lineage SET next_device_sequence = next_device_sequence + 1 WHERE lineage_id = :lineageId")
    suspend fun incrementSequence(lineageId: String): Int

    @Query("SELECT next_device_sequence - 1 FROM journal_lineage WHERE lineage_id = :lineageId")
    suspend fun allocatedSequence(lineageId: String): Long?

    @Transaction
    suspend fun allocateSequence(lineageId: String): Long {
        check(incrementSequence(lineageId) == 1) { "JOURNAL_LINEAGE_NOT_FOUND" }
        return checkNotNull(allocatedSequence(lineageId))
    }

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertOutbox(row: LocalMutationOutboxEntity)

    @Query("SELECT * FROM local_mutation_outbox WHERE local_change_id = :localChangeId")
    suspend fun outbox(localChangeId: String): LocalMutationOutboxEntity?

    @Query("SELECT * FROM local_mutation_outbox WHERE materialization_state = 'UNMATERIALIZED' AND materialized_event_id IS NULL ORDER BY occurred_at_ms ASC, local_change_id ASC LIMIT :limit")
    suspend fun pendingOutbox(limit: Int): List<LocalMutationOutboxEntity>

    @Query("SELECT count(*) FROM local_mutation_outbox")
    suspend fun outboxCount(): Int

    @Query("UPDATE local_mutation_outbox SET materialization_state = 'MATERIALIZED', materialized_event_id = :eventId, materialized_at_ms = :materializedAtMs WHERE local_change_id = :localChangeId AND materialization_state = 'UNMATERIALIZED' AND materialized_event_id IS NULL")
    suspend fun linkOutboxMaterialized(localChangeId: String, eventId: String, materializedAtMs: Long): Int

    @Query("""
        WITH first_blocked AS (
            SELECT min(device_sequence) AS sequence
            FROM offline_journal_event
            WHERE journal_lineage_id = :lineageId
              AND (state = 'SENDING' OR (state = 'PENDING' AND next_attempt_at_ms > :nowMs))
        )
        SELECT event.* FROM offline_journal_event AS event CROSS JOIN first_blocked
        WHERE event.journal_lineage_id = :lineageId AND event.state = 'PENDING'
          AND (first_blocked.sequence IS NULL OR event.device_sequence < first_blocked.sequence)
        ORDER BY event.device_sequence ASC LIMIT :limit
    """)
    suspend fun nextPending(lineageId: String, nowMs: Long, limit: Int): List<OfflineJournalEventEntity>

    @Query("UPDATE offline_journal_event SET state = 'PENDING', lease_token = NULL, lease_expires_at_ms = NULL WHERE journal_lineage_id = :lineageId AND state = 'SENDING' AND lease_expires_at_ms <= :nowMs")
    suspend fun recoverExpiredLeases(lineageId: String, nowMs: Long): Int

    @Query("UPDATE offline_journal_event SET state = 'PENDING', attempt_count = 0, next_attempt_at_ms = NULL, last_error_code = NULL, lease_token = NULL, lease_expires_at_ms = NULL WHERE journal_lineage_id = :lineageId AND state = 'DEAD_LETTER' AND last_error_code = 'JOURNAL_RESET_REQUIRED'")
    suspend fun recoverUnboundJournal(lineageId: String): Int

    @Query("""
        UPDATE offline_journal_event
        SET state = 'PENDING', attempt_count = 0, next_attempt_at_ms = NULL, last_error_code = NULL,
            lease_token = NULL, lease_expires_at_ms = NULL
        WHERE journal_lineage_id = :lineageId AND state IN ('PENDING', 'DEAD_LETTER')
          AND last_error_code IN ('NETWORK_UNAVAILABLE', 'DEVICE_SEQUENCE_GAP', 'PARTIAL_ACK',
                                 'ACK_PROTOCOL_INVALID', 'UNKNOWN_ACK_OUTCOME', 'BATCH_SEQUENCE_NOT_ASCENDING')
    """)
    suspend fun requeueInterruptedSync(lineageId: String): Int

    @Query("""
        SELECT * FROM offline_journal_event
        WHERE journal_lineage_id = :lineageId AND server_profile_id = :profileId
          AND state = 'DEAD_LETTER' AND last_error_code = 'EVENT_HASH_MISMATCH'
          AND event_type = 'LISTENING_EVENT_RECORDED' AND schema_version = 1
          AND aggregate_type = 'LISTENING_EVENT' AND aggregate_local_id = event_id
    """)
    suspend fun rejectedListeningEvents(lineageId: String, profileId: String): List<OfflineJournalEventEntity>

    @Query("""
        UPDATE offline_journal_event
        SET state = 'ACKED', acked_at_ms = :ackedAtMs, next_attempt_at_ms = NULL, last_error_code = NULL,
            lease_token = NULL, lease_expires_at_ms = NULL
        WHERE journal_lineage_id = :lineageId AND server_profile_id = :profileId AND event_id IN (:eventIds)
          AND state = 'DEAD_LETTER' AND last_error_code = 'EVENT_HASH_MISMATCH'
          AND event_type = 'LISTENING_EVENT_RECORDED' AND schema_version = 1
          AND aggregate_type = 'LISTENING_EVENT' AND aggregate_local_id = event_id
    """)
    suspend fun acknowledgeSavedListeningEvents(lineageId: String, profileId: String, eventIds: List<String>, ackedAtMs: Long): Int

    @Query("UPDATE offline_journal_event SET state = 'SENDING', lease_token = :leaseToken, lease_expires_at_ms = :leaseExpiresAtMs, attempt_count = attempt_count + 1 WHERE journal_lineage_id = :lineageId AND event_id = :eventId AND state = 'PENDING'")
    suspend fun lease(lineageId: String, eventId: String, leaseToken: String, leaseExpiresAtMs: Long): Int

    @Query("UPDATE offline_journal_event SET state = 'ACKED', acked_at_ms = :ackedAtMs, lease_token = NULL, lease_expires_at_ms = NULL WHERE journal_lineage_id = :lineageId AND event_id = :eventId AND state = 'SENDING' AND lease_token = :leaseToken")
    suspend fun acknowledge(lineageId: String, eventId: String, leaseToken: String, ackedAtMs: Long): Int

    @Query("UPDATE offline_journal_event SET state = :state, next_attempt_at_ms = :nextAttemptAtMs, last_error_code = :errorCode, lease_token = NULL, lease_expires_at_ms = NULL WHERE journal_lineage_id = :lineageId AND event_id = :eventId AND state = 'SENDING' AND lease_token = :leaseToken")
    suspend fun finishAttempt(lineageId: String, eventId: String, leaseToken: String, state: String, nextAttemptAtMs: Long?, errorCode: String?): Int

    @Query("UPDATE offline_journal_event SET state = 'PENDING', attempt_count = CASE WHEN attempt_count > 0 THEN attempt_count - 1 ELSE 0 END, next_attempt_at_ms = NULL, last_error_code = 'SESSION_REQUIRED', lease_token = NULL, lease_expires_at_ms = NULL WHERE journal_lineage_id = :lineageId AND event_id = :eventId AND state = 'SENDING' AND lease_token = :leaseToken")
    suspend fun releaseForSession(lineageId: String, eventId: String, leaseToken: String): Int

    @Query("UPDATE offline_journal_event SET state = 'PENDING', attempt_count = CASE WHEN attempt_count > 0 THEN attempt_count - 1 ELSE 0 END, next_attempt_at_ms = NULL, last_error_code = NULL, lease_token = NULL, lease_expires_at_ms = NULL WHERE journal_lineage_id = :lineageId AND state = 'SENDING' AND lease_token = :leaseToken")
    suspend fun releaseCancelledLease(lineageId: String, leaseToken: String): Int

    @Query("SELECT * FROM offline_journal_event WHERE journal_lineage_id = :lineageId AND device_sequence >= :fromSequence AND state IN ('ACKED', 'DEAD_LETTER') ORDER BY device_sequence ASC LIMIT :limit")
    suspend fun compactable(lineageId: String, fromSequence: Long, limit: Int): List<OfflineJournalEventEntity>

    @Query("DELETE FROM offline_journal_event WHERE event_id IN (:eventIds) AND state IN ('ACKED', 'DEAD_LETTER')")
    suspend fun deleteTerminal(eventIds: List<String>): Int

    @Query("""SELECT EXISTS (SELECT 1 FROM offline_journal_event WHERE journal_lineage_id = :lineageId
        AND device_sequence = :sequence AND aggregate_local_id = :trackId
        AND event_type = 'USER_TRACK_PREFERENCE_SET' AND state = 'ACKED')""")
    suspend fun preferenceWasAcknowledged(lineageId: String, trackId: String, sequence: Long): Boolean

    @Query("SELECT count(*) FROM offline_journal_event WHERE journal_lineage_id = :lineageId AND state IN ('PENDING', 'SENDING')")
    fun observePendingCount(lineageId: String): Flow<Int>

    @Query("""SELECT EXISTS(SELECT 1 FROM offline_journal_event WHERE journal_lineage_id = :lineageId
        AND aggregate_local_id IN (:ids) AND aggregate_server_id IS NULL AND state IN ('PENDING', 'SENDING')
        AND event_type IN ('USER_TRACK_REF_CREATED','PLAYLIST_CREATED','PLAYLIST_ENTRY_UPSERTED','LIBRARY_ENTRY_UPSERTED'))""")
    suspend fun hasUnacknowledgedCreate(lineageId: String, ids: List<String>): Boolean

    @Query("SELECT count(*) FROM offline_journal_event WHERE journal_lineage_id = :lineageId AND state = 'DEAD_LETTER'")
    fun observeDeadLetterCount(lineageId: String): Flow<Int>

    @Query("""
        SELECT EXISTS(SELECT 1 FROM offline_journal_event
        WHERE server_profile_id = :profile AND aggregate_type = 'PLAYLIST_ENTRY'
            AND aggregate_local_id = :entryId AND state IN ('PENDING', 'SENDING'))
    """)
    suspend fun hasPendingPlaylistEntryChange(profile: String, entryId: String): Boolean

    @Query("SELECT * FROM offline_journal_event WHERE event_id = :eventId")
    suspend fun event(eventId: String): OfflineJournalEventEntity?

    @Query("SELECT count(*) FROM offline_journal_event")
    suspend fun eventCount(): Int

    @Query("SELECT count(*) FROM offline_journal_event WHERE journal_lineage_id = :lineageId")
    suspend fun eventCountForLineage(lineageId: String): Int
}

// Older Android versions recorded moved entries without the remote row version.
private const val LEGACY_PLAYLIST_ORDER = """
    server_profile_id = :profile AND aggregate_type = 'PLAYLIST_ENTRY' AND status = 'OPEN'
    AND reason_code IN ('STALE_VERSION', 'POLICY_REVIEW')
    AND (server_event_id IS NOT NULL OR local_event_id IN (
        SELECT event_id FROM offline_journal_event WHERE server_profile_id = :profile
        AND event_type = 'PLAYLIST_ENTRY_MOVED'
    ))
"""

@Dao
interface SyncDao {
    @Upsert suspend fun upsertCursor(cursor: SyncCursorEntity)
    @Upsert suspend fun upsertRuntimeStatus(status: SyncRuntimeStatusEntity)
    @Query("SELECT * FROM sync_runtime_status WHERE server_profile_id = :profileId") suspend fun runtimeStatus(profileId: String): SyncRuntimeStatusEntity?
    @Query("SELECT * FROM sync_runtime_status WHERE server_profile_id = :profileId") fun observeRuntimeStatus(profileId: String): Flow<SyncRuntimeStatusEntity?>
    @Upsert suspend fun upsertBootstrapState(state: SyncBootstrapStateEntity)
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun insertInteractionFact(fact: RecommendationInteractionFactEntity): Long
    @Query("SELECT * FROM recommendation_interaction_fact WHERE server_profile_id=:profile AND event_id=:eventId")
    suspend fun interactionFact(profile: String, eventId: String): RecommendationInteractionFactEntity?
    @Query("SELECT * FROM sync_bootstrap_state WHERE server_profile_id = :profileId") suspend fun bootstrapState(profileId: String): SyncBootstrapStateEntity?
    @Query("SELECT * FROM sync_cursor WHERE server_profile_id = :profileId") suspend fun cursor(profileId: String): SyncCursorEntity?
    @Query("SELECT * FROM sync_cursor WHERE server_profile_id = :profileId") fun observeCursor(profileId: String): Flow<SyncCursorEntity?>
    @Query("UPDATE sync_cursor SET last_acked_device_sequence = :sequence, updated_at_ms = :nowMs WHERE server_profile_id = :profileId AND last_acked_device_sequence < :sequence AND NOT EXISTS (SELECT 1 FROM offline_journal_event WHERE journal_lineage_id = :lineageId AND device_sequence <= :sequence AND state NOT IN ('ACKED', 'DEAD_LETTER', 'CONFLICT'))") suspend fun advanceAck(profileId: String, lineageId: String, sequence: Long, nowMs: Long): Int
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun markApplied(event: AppliedServerEventEntity): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun defer(event: DeferredServerEventEntity): Long
    @Query("SELECT EXISTS(SELECT 1 FROM applied_server_event WHERE server_profile_id = :profileId AND server_event_id = :eventId)") suspend fun isServerEventApplied(profileId: String, eventId: String): Boolean
    @Query("DELETE FROM deferred_server_event WHERE server_profile_id = :profileId AND server_event_id IN (:eventIds)") suspend fun clearDeferred(profileId: String, eventIds: List<String>): Int
    @Upsert suspend fun upsertRedirect(redirect: AggregateRedirectEntity)
    @Query("SELECT * FROM aggregate_redirect WHERE server_profile_id = :profileId AND aggregate_type = :aggregateType AND alias_local_id = :aliasLocalId") suspend fun redirect(profileId: String, aggregateType: String, aliasLocalId: String): AggregateRedirectEntity?
    @Query("SELECT * FROM aggregate_redirect WHERE server_profile_id = :profileId AND aggregate_type = :aggregateType AND alias_server_id = :aliasServerId") suspend fun redirectByServerId(profileId: String, aggregateType: String, aliasServerId: String): AggregateRedirectEntity?
    @Upsert suspend fun upsertTombstone(row: TombstoneEntity)
    @Query("SELECT * FROM tombstone WHERE server_profile_id = :profileId AND aggregate_type = :aggregateType AND aggregate_server_id = :serverId LIMIT 1") suspend fun tombstoneByServerId(profileId: String, aggregateType: String, serverId: String): TombstoneEntity?
    @Upsert suspend fun upsertConflict(row: SyncConflictEntity)
    @Query("SELECT * FROM sync_conflict WHERE server_profile_id = :profile AND sync_conflict_id = :id")
    suspend fun conflict(profile: String, id: String): SyncConflictEntity?
    @Query("""
        SELECT c.* FROM sync_conflict c
        JOIN playlist_entry e ON e.local_playlist_entry_id = c.aggregate_local_id AND e.server_profile_id = c.server_profile_id
        JOIN playlist p ON p.local_playlist_id = e.local_playlist_id AND p.server_profile_id = e.server_profile_id
        WHERE c.server_profile_id = :profile AND c.status = 'OPEN' AND c.reason_code = 'PLAYLIST_ORDER'
            AND e.removed_at_ms IS NULL AND e.sync_state = 'DIRTY' AND p.deleted_at_ms IS NULL
        ORDER BY c.created_at_ms DESC, c.sync_conflict_id LIMIT 40
    """)
    fun observePlaylistOrderConflicts(profile: String): Flow<List<SyncConflictEntity>>
    @Query("""
        SELECT EXISTS(SELECT 1 FROM sync_conflict WHERE server_profile_id = :profile
        AND aggregate_type = 'PLAYLIST_ENTRY' AND aggregate_local_id = :entryId AND status = 'OPEN'
        AND reason_code IN ('DELETE_VS_EDIT', 'EDIT_VS_DELETE', 'ID_COLLISION', 'REDIRECT_COLLISION'))
    """)
    suspend fun hasBlockingPlaylistConflict(profile: String, entryId: String): Boolean
    @Query("""
        SELECT EXISTS(SELECT 1 FROM sync_conflict WHERE
    """ + LEGACY_PLAYLIST_ORDER + """
        AND (:entryId IS NULL OR aggregate_local_id = :entryId)
        AND aggregate_local_id IN (
            SELECT e.local_playlist_entry_id FROM playlist_entry e
            JOIN playlist p ON p.local_playlist_id = e.local_playlist_id
            WHERE e.server_profile_id = :profile AND e.removed_at_ms IS NULL AND e.sync_state = 'DIRTY'
            AND p.server_profile_id = :profile AND p.deleted_at_ms IS NULL
        ))
    """)
    suspend fun hasLegacyPlaylistOrderConflict(profile: String, entryId: String? = null): Boolean
    @Query("""
        UPDATE sync_conflict SET status = 'SUPERSEDED', resolved_at_ms = :now WHERE
    """ + LEGACY_PLAYLIST_ORDER + " AND aggregate_local_id = :entryId")
    suspend fun supersedeLegacyPlaylistOrderConflicts(profile: String, entryId: String, now: Long): Int
    @Query("SELECT count(*) FROM sync_conflict WHERE server_profile_id = :profileId AND status = 'OPEN'") fun observeOpenConflictCount(profileId: String): Flow<Int>
    @Query("DELETE FROM tombstone WHERE server_profile_id = :profileId AND server_acked = 1 AND retain_until_ms <= :nowMs") suspend fun compactTombstones(profileId: String, nowMs: Long): Int
}

data class LocalRecommendationCandidateRow(
    val localUserTrackRefId: String,
    val recordingId: String,
    val title: String,
    val artist: String,
    val isLocallyAvailable: Boolean,
    val hasVaultCandidate: Boolean,
    val preference: String,
    val excludedFromTaste: Boolean,
    val preferenceUpdatedAtMs: Long,
    val latestListenedAtMs: Long?,
    val latestSkipAtMs: Long?,
)

data class RecentRelevantReleaseRow(
    val profileId: String,
    val localReleaseId: String,
    val title: String,
    val artist: String,
    val releaseDateText: String?,
    val artworkRef: String?,
    val projectionUpdatedAtMs: Long,
    val serverReleaseId: String? = null,
    val releaseGroup: String? = null,
)

/** Bounded raw source row used only to derive one immutable device-local R1B delta. */
data class LocalTemporalJournalRow(
    val sourceEventId: String,
    val ownerUserId: String,
    val serverProfileId: String,
    val deviceId: String,
    val deviceSequence: Long,
    val sourceEventType: String,
    val aggregateLocalId: String,
    val payloadJson: String,
    val sourceRequestSha256: ByteArray,
    val occurredAtMs: Long,
    val recordingId: String?,
)

@Dao
interface RecommendationPackDao {
    @Upsert suspend fun upsert(pack: RecommendationPackEntity)

    // Include unsynced plays and compacted history, even for a themed wave or a
    // different local reference to this recording. Never join by artist or title.
    @Query("""
        WITH history AS (
            SELECT e.local_user_track_ref_id, NULL AS server_recording_id
            FROM queue_snapshot s JOIN queue_entry e ON e.queue_snapshot_id = s.queue_snapshot_id
                AND e.queue_entry_id = s.current_entry_id
            WHERE s.server_profile_id = :profileId AND s.active_listening_event_id IS NOT NULL
            UNION ALL
            SELECT local_user_track_ref_id, server_recording_id FROM listening_event
            WHERE server_profile_id = :profileId
            UNION ALL
            SELECT local_user_track_ref_id, NULLIF(server_recording_key, '') FROM listening_track_totals
            WHERE server_profile_id = :profileId AND play_session_count > 0
        )
        SELECT COALESCE(h.server_recording_id, u.server_recording_id) AS recordingId
        FROM history h LEFT JOIN user_track_ref u ON u.local_user_track_ref_id = h.local_user_track_ref_id
            AND u.server_profile_id = :profileId
        WHERE COALESCE(h.server_recording_id, u.server_recording_id) IN (:recordingIds)
        UNION
        SELECT u.server_recording_id FROM user_track_ref u
        JOIN user_track_preference p ON p.local_user_track_ref_id = u.local_user_track_ref_id
        WHERE u.server_profile_id = :profileId AND p.server_profile_id = :profileId
          AND u.server_recording_id IN (:recordingIds)
          AND (p.preference <> 'NEUTRAL' OR p.rating IS NOT NULL OR p.excluded_from_taste = 1)
    """)
    suspend fun knownRecordings(profileId: String, recordingIds: List<String>): List<String>

    @Query("SELECT * FROM recommendation_pack WHERE server_profile_id = :profileId AND owner_user_id = :userId ORDER BY created_at_ms DESC, offline_pack_id DESC LIMIT :limit")
    suspend fun latest(profileId: String, userId: String, limit: Int): List<RecommendationPackEntity>

    @Query("SELECT * FROM recommendation_pack WHERE offline_pack_id = :packId AND server_profile_id = :profileId AND owner_user_id = :userId LIMIT 1")
    suspend fun pack(packId: String, profileId: String, userId: String): RecommendationPackEntity?

    @Query("SELECT * FROM recommendation_pack WHERE server_profile_id = :profileId AND owner_user_id = :userId AND expires_at_ms > :nowMs ORDER BY created_at_ms DESC, offline_pack_id DESC LIMIT 1")
    suspend fun active(profileId: String, userId: String, nowMs: Long): RecommendationPackEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertDelta(delta: RecommendationTemporalDeltaEntity)

    @Query("SELECT * FROM recommendation_temporal_delta WHERE server_profile_id = :profileId AND owner_user_id = :userId AND device_id = :deviceId AND offline_pack_id = :packId AND recommendation_request_id = :requestId LIMIT 1")
    suspend fun delta(profileId: String, userId: String, deviceId: String, packId: String, requestId: String): RecommendationTemporalDeltaEntity?

    // The parent FK cascades to its deltas only. Presentation identities and journal events survive.
    @Query("""
        DELETE FROM recommendation_pack WHERE offline_pack_id IN (
            SELECT p.offline_pack_id FROM recommendation_pack p
            JOIN sync_cursor sc ON sc.server_profile_id = p.server_profile_id
            JOIN journal_lineage owner ON owner.lineage_id = sc.journal_lineage_id
                AND owner.user_id = p.owner_user_id
            WHERE p.server_profile_id = :profileId AND p.owner_user_id = :userId
                AND sc.device_id = :deviceId AND (:journalEpoch IS NULL OR sc.journal_epoch = :journalEpoch)
                AND p.expires_at_ms < :expiredBeforeMs
            ORDER BY p.expires_at_ms LIMIT :batchSize
        )
    """)
    suspend fun deleteExpiredPackBatch(
        profileId: String, userId: String, deviceId: String, journalEpoch: String?,
        expiredBeforeMs: Long, batchSize: Int,
    ): Int

    @Query("""DELETE FROM recommendation_temporal_delta
        WHERE server_profile_id = :profileId AND owner_user_id = :userId
            AND device_id = :deviceId AND expires_at_ms <= :nowMs""")
    suspend fun deleteExpiredDeltas(profileId: String, userId: String, deviceId: String, nowMs: Long): Int

    @Query("DELETE FROM recommendation_presentation WHERE server_profile_id = :profileId")
    suspend fun deletePresentationsForProfile(profileId: String): Int

    @Query("DELETE FROM recommendation_temporal_delta WHERE server_profile_id = :profileId")
    suspend fun deleteDeltasForProfile(profileId: String): Int

    @Query("DELETE FROM recommendation_pack WHERE server_profile_id = :profileId")
    suspend fun deletePacksForProfile(profileId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertPresentation(row: RecommendationPresentationEntity)

    @Query("SELECT * FROM recommendation_presentation WHERE server_profile_id = :profileId AND owner_user_id = :userId AND presentation_id = :presentationId AND recommendation_request_id = :requestId AND source_rank = :sourceRank")
    suspend fun presentation(profileId: String, userId: String, presentationId: String, requestId: String, sourceRank: Int): RecommendationPresentationEntity?

    @Query("SELECT * FROM recommendation_presentation WHERE impression_event_id = :eventId")
    suspend fun presentationByEventId(eventId: String): RecommendationPresentationEntity?

    @Query("SELECT count(*) FROM recommendation_presentation WHERE server_profile_id = :profileId AND owner_user_id = :userId")
    suspend fun presentationCount(profileId: String, userId: String): Int

    @Query("SELECT count(*) FROM recommendation_temporal_delta WHERE server_profile_id = :profileId AND owner_user_id = :userId")
    suspend fun deltaCount(profileId: String, userId: String): Int

    @Query(
        """
        SELECT
            e.event_id AS sourceEventId,
            e.user_id AS ownerUserId,
            e.server_profile_id AS serverProfileId,
            e.device_id AS deviceId,
            e.device_sequence AS deviceSequence,
            e.event_type AS sourceEventType,
            e.aggregate_local_id AS aggregateLocalId,
            e.payload_json AS payloadJson,
            e.request_hash AS sourceRequestSha256,
            e.occurred_at_ms AS occurredAtMs,
            COALESCE(preference_track.server_recording_id, listening_track.server_recording_id) AS recordingId
        FROM offline_journal_event e
        LEFT JOIN user_track_ref preference_track
          ON e.event_type = 'USER_TRACK_PREFERENCE_SET'
         AND preference_track.local_user_track_ref_id = e.aggregate_local_id
         AND preference_track.server_profile_id = e.server_profile_id
         AND preference_track.deleted_at_ms IS NULL
        LEFT JOIN user_track_ref listening_track
          ON e.event_type = 'LISTENING_EVENT_RECORDED'
         AND listening_track.local_user_track_ref_id = json_extract(e.payload_json, '$.local_user_track_ref_id')
         AND listening_track.server_profile_id = e.server_profile_id
         AND listening_track.deleted_at_ms IS NULL
        WHERE e.server_profile_id = :profileId
          AND e.user_id = :userId
          AND e.device_id = :deviceId
          AND e.event_type IN ('USER_TRACK_PREFERENCE_SET', 'LISTENING_EVENT_RECORDED')
          AND e.state IN ('PENDING', 'SENDING')
          AND e.occurred_at_ms > :cutoffAtMs
          AND e.occurred_at_ms <= :nowMs
        ORDER BY e.occurred_at_ms DESC, e.device_sequence DESC, e.event_id DESC
        LIMIT :limit
        """,
    )
    suspend fun localTemporalEvents(
        profileId: String,
        userId: String,
        deviceId: String,
        cutoffAtMs: Long,
        nowMs: Long,
        limit: Int,
    ): List<LocalTemporalJournalRow>

    @Query(
        """
        SELECT
            u.local_user_track_ref_id AS localUserTrackRefId,
            u.server_recording_id AS recordingId,
            COALESCE(r.title, u.raw_title, 'Unknown track') AS title,
            COALESCE(r.display_artist, u.raw_artist, 'Unknown artist') AS artist,
            CASE WHEN
                (:requireDeviceAudio = 0 AND le.availability_status = 'LOCAL')
                OR EXISTS (
                    SELECT 1 FROM local_audio_state a
                    WHERE a.local_user_track_ref_id = u.local_user_track_ref_id
                      AND a.status = 'AVAILABLE'
                      AND (:requireDeviceAudio = 0 OR a.persisted_uri_permission = 1 OR a.content_uri LIKE 'content://media/%')
                )
                OR EXISTS (
                    SELECT 1 FROM download_intent d
                    WHERE d.local_user_track_ref_id = u.local_user_track_ref_id
                      AND d.state = 'COMPLETED'
                      AND (:requireDeviceAudio = 0 OR d.server_profile_id = :profileId)
                )
            THEN 1 ELSE 0 END AS isLocallyAvailable,
            CASE WHEN u.server_user_track_ref_id IS NOT NULL AND (
                le.availability_status = 'VAULT'
                OR (le.local_library_entry_id IS NULL AND u.sync_state = 'CLEAN')
                OR EXISTS (
                    SELECT 1 FROM local_audio_state a
                    WHERE a.local_user_track_ref_id = u.local_user_track_ref_id AND a.server_audio_variant_id IS NOT NULL
                )
            ) THEN 1 ELSE 0 END AS hasVaultCandidate,
            COALESCE(p.preference, 'NEUTRAL') AS preference,
            COALESCE(p.excluded_from_taste, 0) AS excludedFromTaste,
            COALESCE(p.updated_at_ms, 0) AS preferenceUpdatedAtMs,
            recent.lastListen AS latestListenedAtMs,
            recent.lastSkip AS latestSkipAtMs
        FROM sync_cursor sc
        JOIN journal_lineage owner
          ON owner.lineage_id = sc.journal_lineage_id
         AND owner.user_id = :userId
        JOIN user_track_ref u ON u.server_profile_id = sc.server_profile_id
        LEFT JOIN (
            SELECT local_user_track_ref_id, max(started_at_ms) AS lastListen,
                   max(CASE WHEN wave_end_reason IN ('SLEEP_TIMER', 'AUTO', 'ERROR', 'EXIT') THEN NULL
                            WHEN completion_ratio < 0.2 OR (completion_ratio IS NULL AND played_ms < 30000)
                            THEN started_at_ms END) AS lastSkip
            FROM """ + RECOMMENDATION_OUTCOMES + """
            WHERE server_profile_id = :profileId AND started_at_ms > :now - 2592000000 AND started_at_ms <= :now
            GROUP BY local_user_track_ref_id
        ) recent ON recent.local_user_track_ref_id = u.local_user_track_ref_id
        LEFT JOIN recording_projection r ON r.local_recording_id = u.local_recording_id
        LEFT JOIN library_entry le
          ON le.local_user_track_ref_id = u.local_user_track_ref_id
         AND le.server_profile_id = :profileId
         AND le.removed_at_ms IS NULL
        LEFT JOIN user_track_preference p
          ON p.local_user_track_ref_id = u.local_user_track_ref_id
         AND p.server_profile_id = :profileId
        WHERE sc.server_profile_id = :profileId
          AND u.server_profile_id = :profileId
          AND u.server_recording_id IN (:recordingIds)
          AND u.deleted_at_ms IS NULL
          AND (:activeLibraryOnly = 0 OR le.local_library_entry_id IS NOT NULL)
          AND (
              (u.local_recording_id IS NULL AND u.resolution_status = 'RESOLVED')
              OR (r.is_deleted = 0 AND r.redirect_server_recording_id IS NULL
                  AND r.server_recording_id = u.server_recording_id)
          )
          AND """ + WAVE_ALLOWED + """
        ORDER BY u.local_user_track_ref_id ASC
        LIMIT :limit
        """,
    )
    suspend fun localCandidates(
        profileId: String,
        userId: String,
        recordingIds: List<String>,
        limit: Int,
        activeLibraryOnly: Boolean = false,
        requireDeviceAudio: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): List<LocalRecommendationCandidateRow>

    @Query(
        """
        SELECT DISTINCT
            sc.server_profile_id AS profileId,
            rel.local_release_id AS localReleaseId,
            rel.server_release_id AS serverReleaseId,
            rel.server_release_group_id AS releaseGroup,
            rel.title AS title,
            rel.display_artist AS artist,
            rel.release_date_text AS releaseDateText,
            rel.artwork_ref AS artworkRef,
            rel.projection_updated_at_ms AS projectionUpdatedAtMs
        FROM sync_cursor sc
        JOIN journal_lineage owner
          ON owner.lineage_id = sc.journal_lineage_id
         AND owner.user_id = :userId
        CROSS JOIN release_projection rel
        WHERE sc.server_profile_id = :profileId
          AND rel.is_deleted = 0
          AND ((length(rel.release_date_text) = 10 AND rel.release_date_text BETWEEN :firstDay AND :lastDay)
               OR rel.release_date_text = substr(:lastDay, 1, 7))
          AND EXISTS (
            SELECT 1
            FROM user_track_ref u
            JOIN recording_projection owned ON owned.local_recording_id = u.local_recording_id
            JOIN library_entry le
              ON le.local_user_track_ref_id = u.local_user_track_ref_id
             AND le.server_profile_id = :profileId
             AND le.removed_at_ms IS NULL
            WHERE u.server_profile_id = :profileId
              AND u.deleted_at_ms IS NULL
              AND owned.is_deleted = 0
              AND owned.normalized_artist = LOWER(TRIM(rel.display_artist))
          )
        ORDER BY rel.release_date_text DESC, rel.projection_updated_at_ms DESC, rel.local_release_id ASC
        """,
    )
    suspend fun recentRelevantReleases(profileId: String, userId: String, firstDay: String, lastDay: String): List<RecentRelevantReleaseRow>

    @Query("""
        WITH evidence(ref, liked, day) AS (
            SELECT local_user_track_ref_id, 1, -1 FROM user_track_preference
            WHERE server_profile_id = :profile AND preference = 'LIKED' AND excluded_from_taste = 0
            UNION ALL
            SELECT DISTINCT e.local_user_track_ref_id, 0, e.started_at_ms / 86400000
            FROM """ + RECOMMENDATION_LISTENS + """ e
            WHERE e.server_profile_id = :profile AND e.started_at_ms BETWEEN :since AND :through
              AND (e.played_ms >= 30000 OR e.completion_ratio >= 0.8)
            UNION ALL
            SELECT local_user_track_ref_id, 0, started_at_ms / 86400000
            FROM moment_release_listen
            WHERE server_profile_id = :profile AND started_at_ms BETWEEN :since AND :through
        )
        SELECT DISTINCT coalesce(r.display_artist,u.raw_artist,'') AS artist,
            CASE WHEN liked = 1 THEN coalesce(u.server_recording_id, r.server_recording_id,
                u.local_recording_id, u.local_user_track_ref_id) END AS likedTrack,
            day FROM evidence JOIN user_track_ref u ON u.local_user_track_ref_id = ref
            LEFT JOIN recording_projection r ON r.local_recording_id = u.local_recording_id
            LEFT JOIN user_track_preference p ON p.local_user_track_ref_id = ref AND p.server_profile_id = :profile
        WHERE u.server_profile_id = :profile AND u.deleted_at_ms IS NULL AND coalesce(r.is_deleted,0) = 0
          AND coalesce(p.excluded_from_taste,0) = 0 AND coalesce(p.preference,'') != 'DISLIKED'
    """)
    suspend fun releaseArtistActivity(profile: String, since: Long, through: Long): List<ReleaseArtistActivity>

}

@Dao
interface SearchDao {
    @Query("""SELECT u.local_user_track_ref_id AS trackId, json_extract(m.payload_json, '$.fields.mb_recording_id') AS mbid,
        d.media3_download_id AS downloadId,
        ((:vault AND u.server_user_track_ref_id IS NOT NULL AND u.server_recording_id IS NOT NULL AND u.resolution_status='RESOLVED')
            OR EXISTS (SELECT 1 FROM user_track_ref sibling JOIN local_audio_state a
                ON a.local_user_track_ref_id=sibling.local_user_track_ref_id
                WHERE sibling.server_profile_id=:profile AND sibling.deleted_at_ms IS NULL
                AND (sibling.local_user_track_ref_id=u.local_user_track_ref_id OR sibling.server_recording_id=u.server_recording_id
                    OR (sibling.local_recording_id=u.local_recording_id AND (sibling.server_recording_id IS NULL OR u.server_recording_id IS NULL)))
                AND a.status='AVAILABLE' AND (a.persisted_uri_permission=1 OR a.content_uri LIKE 'content://media/%'))) AS fallback
        FROM user_track_ref u LEFT JOIN track_metadata_projection m ON m.server_profile_id=u.server_profile_id
            AND m.local_user_track_ref_id=u.local_user_track_ref_id
        LEFT JOIN download_intent d ON d.local_user_track_ref_id=u.local_user_track_ref_id
            AND COALESCE(d.server_profile_id,'legacy-unscoped')=:profile
            AND d.state='COMPLETED' AND d.media3_download_id IS NOT NULL
        WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL
            AND (u.local_user_track_ref_id IN (:refs) OR json_extract(m.payload_json, '$.fields.mb_recording_id') IN (:mbids))
        ORDER BY u.local_user_track_ref_id""")
    fun artistPlaybackRefs(profile: String, refs: List<String>, mbids: List<String>, vault: Boolean): Flow<List<ArtistPlaybackSource>>

    @Query(OFFLINE_IDS)
    fun offlineTrackIds(profileId: String, trackIds: List<String>, permanentOnly: Boolean = false): Flow<List<String>>

    @Query(OFFLINE_IDS)
    suspend fun offlineForQueue(profileId: String, trackIds: List<String>, permanentOnly: Boolean = false): List<String>

    companion object {
        private const val OFFLINE_IDS = """
            SELECT u.local_user_track_ref_id FROM user_track_ref u
            WHERE u.server_profile_id = :profileId AND u.deleted_at_ms IS NULL
              AND u.local_user_track_ref_id IN (:trackIds)
              AND (EXISTS (
                  SELECT 1 FROM local_audio_state a WHERE a.local_user_track_ref_id = u.local_user_track_ref_id
                    AND a.status = 'AVAILABLE' AND (a.persisted_uri_permission = 1 OR a.content_uri LIKE 'content://media/%')
              ) OR EXISTS (
                  SELECT 1 FROM download_intent d WHERE d.local_user_track_ref_id = u.local_user_track_ref_id
                    AND COALESCE(d.server_profile_id, 'legacy-unscoped') = u.server_profile_id
                    AND d.state = 'COMPLETED' AND d.media3_download_id IS NOT NULL
                    AND (:permanentOnly = 0 OR d.desired_storage_class IN ('PINNED','USER_DOWNLOAD'))
              ))
        """
    }

    @Query("""
        SELECT DISTINCT json_extract(m.payload_json, '$.fields.mb_recording_id')
        FROM track_metadata_projection m JOIN user_track_ref u
          ON u.local_user_track_ref_id=m.local_user_track_ref_id AND u.server_profile_id=m.server_profile_id
        WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL
          AND json_extract(m.payload_json, '$.fields.mb_recording_id') IN (:mbids)
          AND (EXISTS (SELECT 1 FROM local_audio_state a WHERE a.local_user_track_ref_id=u.local_user_track_ref_id
               AND a.status='AVAILABLE' AND (a.persisted_uri_permission=1 OR a.content_uri LIKE 'content://media/%'))
            OR EXISTS (SELECT 1 FROM download_intent d WHERE d.local_user_track_ref_id=u.local_user_track_ref_id
               AND d.server_profile_id=u.server_profile_id AND d.state='COMPLETED' AND d.media3_download_id IS NOT NULL))
    """)
    fun offlineCatalogueRecordings(profile: String, mbids: List<String>): Flow<List<String>>

    @Query("""SELECT json_extract(m.payload_json, '$.fields.mb_recording_id') AS mbid,
        u.local_user_track_ref_id AS trackId, u.server_recording_id AS recordingId,
        CASE WHEN json_type(m.payload_json,'$.fields.title') IS NULL THEN coalesce(u.raw_title, r.title)
            ELSE json_extract(m.payload_json,'$.fields.title') END AS title,
        CASE WHEN json_type(m.payload_json,'$.fields.artist') IS NULL THEN coalesce(u.raw_artist, r.display_artist)
            ELSE json_extract(m.payload_json,'$.fields.artist') END AS artist,
        max(e.started_at_ms) AS lastPlayedMs
        FROM """ + TRACK_LISTENS + """ e JOIN user_track_ref u ON u.local_user_track_ref_id = e.local_user_track_ref_id
            AND u.server_profile_id = e.server_profile_id AND u.deleted_at_ms IS NULL
        LEFT JOIN recording_projection r ON r.local_recording_id = u.local_recording_id AND r.is_deleted = 0
        LEFT JOIN track_metadata_projection m ON m.server_profile_id = u.server_profile_id
            AND m.local_user_track_ref_id = u.local_user_track_ref_id
        WHERE e.server_profile_id = :profile
            AND (json_extract(m.payload_json, '$.fields.mb_recording_id') IN (:mbids)
                OR (:artistId IS NOT NULL AND EXISTS (
                    SELECT 1 FROM catalog_artist_credit_link l
                    JOIN artist_credit_name_projection n ON n.server_profile_id = l.server_profile_id
                        AND n.server_artist_credit_id = l.server_artist_credit_id
                    JOIN catalog_artist_credit_link_owner o ON o.server_profile_id = l.server_profile_id
                        AND o.subject_type = l.subject_type AND o.subject_server_id = l.subject_server_id
                        AND o.owner_scope_id = l.owner_scope_id
                    WHERE l.server_profile_id = u.server_profile_id AND l.subject_type = 'RECORDING'
                        AND l.subject_server_id = u.server_recording_id AND o.owner_recording_id = u.server_recording_id
                        AND l.deleted_at_ms IS NULL AND l.owner_scope_complete = 1 AND n.server_artist_id = :artistId)))
        GROUP BY u.local_user_track_ref_id""")
    fun heardCatalogueRecordings(profile: String, artistId: String?, mbids: List<String>): Flow<List<HeardCatalogueTrack>>

    @Query("""
        SELECT local_user_track_ref_id FROM user_track_ref
        WHERE server_profile_id=:profile AND deleted_at_ms IS NULL AND local_user_track_ref_id>:after
            AND (raw_artist IS NOT NULL OR instr(raw_title, '.')>0 OR instr(raw_title, '_')>0 OR instr(raw_title, '|')>0 OR instr(raw_title, ' ')>0
            OR instr(raw_title, ' - ')>0 OR instr(raw_title, ' – ')>0 OR instr(raw_title, ' — ')>0
            OR instr(raw_title, '(')>0 OR instr(raw_title, '[')>0
            OR EXISTS (SELECT 1 FROM track_metadata_projection m
              WHERE m.server_profile_id=:profile AND m.local_user_track_ref_id=user_track_ref.local_user_track_ref_id
                  AND json_type(m.payload_json,'$.fields.title')='text'))
        ORDER BY local_user_track_ref_id LIMIT :limit
    """)
    suspend fun filenameIndexBatch(profile: String, after: String, limit: Int): List<String>

    @Query("SELECT * FROM track_search_content WHERE local_user_track_ref_id = :trackRefId LIMIT 1") suspend fun contentForTrack(trackRefId: String): TrackSearchContentEntity?
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertContent(row: TrackSearchContentEntity): Long
    @Insert(onConflict = OnConflictStrategy.ABORT) suspend fun insertContents(rows: List<TrackSearchContentEntity>): List<Long>
    @Update suspend fun updateContent(row: TrackSearchContentEntity): Int
    @Delete suspend fun deleteContent(row: TrackSearchContentEntity): Int
    @Query("SELECT c.local_user_track_ref_id FROM track_search_fts f JOIN track_search_content c ON c.rowid = f.rowid WHERE track_search_fts MATCH :query ORDER BY bm25(track_search_fts), c.rowid ASC LIMIT :limit") suspend fun search(query: String, limit: Int): List<String>
    @Query("SELECT c.local_user_track_ref_id FROM track_search_fts f JOIN track_search_content c ON c.rowid = f.rowid JOIN user_track_ref u ON u.local_user_track_ref_id = c.local_user_track_ref_id WHERE track_search_fts MATCH :query AND u.deleted_at_ms IS NULL AND u.server_profile_id = :profileId ORDER BY bm25(track_search_fts), c.rowid ASC LIMIT :limit") suspend fun searchForProfile(query: String, profileId: String, limit: Int): List<String>
    @Query("SELECT c.local_user_track_ref_id FROM track_search_fts f JOIN track_search_content c ON c.rowid = f.rowid JOIN user_track_ref u ON u.local_user_track_ref_id = c.local_user_track_ref_id WHERE track_search_fts MATCH :query AND u.deleted_at_ms IS NULL AND u.server_profile_id = 'legacy-unscoped' ORDER BY bm25(track_search_fts), c.rowid ASC LIMIT :limit") suspend fun searchLegacy(query: String, limit: Int): List<String>
    @Query("DELETE FROM track_search_content") suspend fun clearContent(): Int
}

data class ReleaseArtistActivity(val artist: String, val likedTrack: String?, val day: Long)
