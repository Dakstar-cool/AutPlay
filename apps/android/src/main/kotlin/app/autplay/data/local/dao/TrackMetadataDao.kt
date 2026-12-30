package app.autplay.data.local.dao

import androidx.room3.Dao
import androidx.room3.Embedded
import androidx.room3.Query
import androidx.room3.Upsert
import app.autplay.data.local.RECENT_WAVE_LISTENS
import app.autplay.data.local.entity.TrackMetadataEntity
import app.autplay.data.local.entity.MetadataArtworkEntity
import kotlinx.coroutines.flow.Flow

data class CoverSource(val sha: String?, val ref: String?, val path: String?, val releaseMbid: String?)
data class WaveCover(val track: String, val hasMetadata: Boolean, @Embedded val source: CoverSource)

data class ArtworkReference(val profile: String, val sha: String?, val portrait: String?, val releaseMbid: String?)
data class EmbeddedArtwork(val profile: String, val sha: String?)

// A recording can be playable through another reference. Match LocalAudioDao.otherAudioForRecording,
// including its conflict rule, without joining an entire library to itself.
private const val OFFLINE_REFS = """
    WITH sources AS (
        SELECT u.server_profile_id, u.local_user_track_ref_id, u.server_recording_id, u.local_recording_id
        FROM download_intent d JOIN user_track_ref u USING(local_user_track_ref_id)
        WHERE COALESCE(d.server_profile_id,'legacy-unscoped')=u.server_profile_id
          AND d.state NOT IN ('FAILED','CANCELLED','CANCELED')
        UNION
        SELECT u.server_profile_id, u.local_user_track_ref_id, u.server_recording_id, u.local_recording_id
        FROM local_audio_state l JOIN user_track_ref u USING(local_user_track_ref_id)
    ), offline AS (
        SELECT server_profile_id, local_user_track_ref_id FROM sources
        UNION
        SELECT u.server_profile_id, u.local_user_track_ref_id FROM sources s
        CROSS JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id
          ON u.server_profile_id=s.server_profile_id AND u.server_recording_id=s.server_recording_id
        WHERE u.deleted_at_ms IS NULL
        UNION
        SELECT u.server_profile_id, u.local_user_track_ref_id FROM sources s
        CROSS JOIN user_track_ref u INDEXED BY index_user_track_ref_local_recording_id
          ON u.server_profile_id=s.server_profile_id AND u.local_recording_id=s.local_recording_id
        WHERE u.deleted_at_ms IS NULL AND (s.server_recording_id IS NULL OR u.server_recording_id IS NULL)
    )
"""

private const val COVER_RELEASE = """
    COALESCE(CASE WHEN json_valid(m.payload_json) THEN NULLIF(json_extract(m.payload_json,'$.fields.mb_release_id'), '') END, (
        SELECT CASE WHEN COUNT(DISTINCT e.releaseMbid) = 1 THEN MIN(e.releaseMbid) END
        FROM catalog_edition_track e
        WHERE e.profile = u.server_profile_id AND e.recordingId = u.server_recording_id AND e.deleted = 0
    ))
"""

// Ordinary browsing reads through the cache. Re-fetching the entire library after each
// sync would immediately refill the space reclaimed by maintenance.
private const val MISSING_ARTWORK = """
    FROM offline o CROSS JOIN user_track_ref u USING(server_profile_id,local_user_track_ref_id)
    CROSS JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)
    LEFT JOIN metadata_artwork_cache a ON a.server_profile_id=m.server_profile_id AND a.sha256=m.artwork_sha256
    WHERE o.server_profile_id=:profile AND m.artwork_sha256>=:lowerSha AND m.artwork_sha256<:upperSha
      AND a.sha256 IS NULL AND u.deleted_at_ms IS NULL AND u.server_user_track_ref_id IS NOT NULL
"""

data class LocalTagSource(val track: String, val uri: String)

data class ArtistPortraitSource(val ref: String, val image: String)

// A metadata revision may outlive a relink. Bind wave evidence to the current recording on every read.
data class WaveMetadataRow(@Embedded val metadata: TrackMetadataEntity, val recordingId: String?)

private const val WAVE_METADATA = """
    SELECT m.*, u.server_recording_id AS recordingId
    FROM track_metadata_projection m JOIN user_track_ref u USING(server_profile_id, local_user_track_ref_id)
    WHERE m.server_profile_id = :profile AND u.deleted_at_ms IS NULL
"""

data class WheelListeningTime(val genres: String, val playedMs: Long)
data class WheelArtistGenres(val artist: String?, val genres: String, val tracks: Long, val liked: Long)

@Dao
interface TrackMetadataDao {
    @Query("""
        WITH portable AS (
            SELECT p.record_id, p.account_id, p.document_json AS doc,
                json_extract(p.document_json,'$.genres') AS genres
            FROM portable_account_record p JOIN portable_account_scope s ON s.account_id=p.account_id
            WHERE s.profile_id=:profile AND p.kind='LISTENING'
              AND json_extract(p.document_json,'$.started_at_ms') BETWEEN :since AND :now
        ), listened AS (
            SELECT CASE WHEN json_valid(m.payload_json) THEN
                CASE WHEN json_type(m.payload_json,'$.fields.genres')='array'
                     THEN json_extract(m.payload_json,'$.fields.genres') END END AS genres, e.played_ms
            FROM """ + RECENT_WAVE_LISTENS + """ e JOIN track_metadata_projection m
              ON m.server_profile_id=e.server_profile_id AND m.local_user_track_ref_id=e.local_user_track_ref_id
            LEFT JOIN user_track_preference pref ON pref.server_profile_id=e.server_profile_id
              AND pref.local_user_track_ref_id=e.local_user_track_ref_id
            LEFT JOIN portable_account_scope s ON s.profile_id=e.server_profile_id
            LEFT JOIN portable_listening_alias a ON a.account_id=s.account_id AND a.event_id=e.listening_event_id
            LEFT JOIN portable_account_record copy ON copy.account_id=s.account_id AND copy.kind='LISTENING'
              AND copy.record_id=coalesce(a.record_id,e.listening_event_id)
            WHERE e.server_profile_id=:profile AND e.started_at_ms BETWEEN :since AND :now
              AND coalesce(pref.excluded_from_taste,0)=0 AND coalesce(pref.preference,'NEUTRAL')<>'DISLIKED'
              AND coalesce(json_array_length(copy.document_json,'$.genres'),0)=0
              AND coalesce(json_extract(copy.document_json,'$.excluded_from_taste'),0)=0
            UNION ALL
            SELECT p.genres,json_extract(p.doc,'$.played_ms') FROM portable p
            WHERE json_extract(p.doc,'$.played_ms')>0 AND json_extract(p.doc,'$.excluded_from_taste')=0
        ) SELECT genres,sum(played_ms) AS playedMs FROM listened
          WHERE json_array_length(genres)>0 GROUP BY genres
    """)
    suspend fun wheelListening(profile: String, since: Long, now: Long): List<WheelListeningTime>

    @Query("""
        SELECT coalesce(json_extract(m.payload_json,'$.fields.artist'),u.raw_artist) AS artist,
               json_extract(m.payload_json,'$.fields.genres') AS genres, count(*) AS tracks,
               sum(CASE WHEN p.preference='LIKED' THEN 1 ELSE 0 END) AS liked
        FROM user_track_ref u JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)
        LEFT JOIN user_track_preference p USING(server_profile_id,local_user_track_ref_id)
        WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL
          AND CASE WHEN json_valid(m.payload_json) THEN json_type(m.payload_json,'$.fields.genres')='array'
              AND json_array_length(m.payload_json,'$.fields.genres') BETWEEN 1 AND 12 ELSE 0 END
          AND coalesce(p.excluded_from_taste,0)=0 AND coalesce(p.preference,'NEUTRAL')<>'DISLIKED'
          AND EXISTS (SELECT 1 FROM library_entry l WHERE l.server_profile_id=u.server_profile_id
              AND l.local_user_track_ref_id=u.local_user_track_ref_id AND l.removed_at_ms IS NULL)
        GROUP BY artist, genres
    """)
    suspend fun wheelArtistGenres(profile: String): List<WheelArtistGenres>

    @Query("""SELECT local_user_track_ref_id FROM track_metadata_projection WHERE server_profile_id=:profile
        AND local_user_track_ref_id IN (:ids) AND artwork_sha256 IS NOT NULL""")
    suspend fun tracksWithArtwork(profile: String, ids: List<String>): List<String>

    // Look up candidate tracks before reading metadata for an artist portrait.
    @Query("""WITH candidates AS (
        SELECT local_user_track_ref_id FROM user_track_ref
        WHERE server_profile_id=:profile AND local_user_track_ref_id IN (:tracks)
        UNION
        SELECT u.local_user_track_ref_id
        FROM artist_credit_name_projection n
        CROSS JOIN catalog_artist_credit_link l USING(server_profile_id,server_artist_credit_id)
        CROSS JOIN user_track_ref u INDEXED BY index_user_track_ref_server_recording_id
          ON u.server_profile_id=l.server_profile_id AND u.server_recording_id=l.subject_server_id
        WHERE n.server_profile_id=:profile AND n.server_artist_id IN (:artists)
          AND l.subject_type='RECORDING' AND l.deleted_at_ms IS NULL AND l.owner_scope_complete=1
          AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o WHERE o.server_profile_id=l.server_profile_id
            AND o.subject_type=l.subject_type AND o.subject_server_id=l.subject_server_id
            AND o.owner_scope_id=l.owner_scope_id AND o.owner_recording_id=l.subject_server_id)
    )
    SELECT u.server_user_track_ref_id AS ref, json_extract(m.payload_json,'$.catalog_artist_image_v1') AS image
    FROM candidates c CROSS JOIN user_track_ref u USING(local_user_track_ref_id)
    CROSS JOIN track_metadata_projection m ON m.server_profile_id=u.server_profile_id AND m.local_user_track_ref_id=u.local_user_track_ref_id
    WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL AND u.server_user_track_ref_id IS NOT NULL
      AND json_type(m.payload_json,'$.catalog_artist_image_v1')='object'
    ORDER BY u.server_user_track_ref_id""")
    fun portraitSources(profile: String, tracks: List<String>, artists: List<String>): Flow<List<ArtistPortraitSource>>

    @Query("""SELECT m.artwork_sha256 AS sha, u.server_user_track_ref_id AS ref, a.file_path AS path,
            """ + COVER_RELEASE + """ AS releaseMbid
        FROM user_track_ref u LEFT JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)
        LEFT JOIN metadata_artwork_cache a ON a.server_profile_id=m.server_profile_id AND a.sha256=m.artwork_sha256
        WHERE u.server_profile_id=:profile AND u.local_user_track_ref_id=:track AND u.deleted_at_ms IS NULL""")
    fun coverSource(profile: String, track: String): Flow<CoverSource?>

    @Query("""SELECT u.local_user_track_ref_id AS track, m.local_user_track_ref_id IS NOT NULL AS hasMetadata,
            m.artwork_sha256 AS sha, u.server_user_track_ref_id AS ref, a.file_path AS path,
            """ + COVER_RELEASE + """ AS releaseMbid
        FROM user_track_ref u LEFT JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)
        LEFT JOIN metadata_artwork_cache a ON a.server_profile_id=m.server_profile_id AND a.sha256=m.artwork_sha256
        WHERE u.server_profile_id=:profile AND u.local_user_track_ref_id IN (:tracks) AND u.deleted_at_ms IS NULL""")
    suspend fun waveCovers(profile: String, tracks: List<String>): List<WaveCover>

    @Upsert suspend fun upsert(row: TrackMetadataEntity)
    @Upsert suspend fun upsertArtwork(row: MetadataArtworkEntity)
    @Query("SELECT * FROM track_metadata_projection WHERE server_profile_id=:profile AND local_user_track_ref_id=:track")
    suspend fun get(profile: String, track: String): TrackMetadataEntity?
    @Query("SELECT * FROM track_metadata_projection WHERE server_profile_id=:profile AND local_user_track_ref_id=:track")
    fun observe(profile: String, track: String): Flow<TrackMetadataEntity?>
    @Query("SELECT COALESCE(SUM(updated_at_ms),0) FROM track_metadata_projection WHERE server_profile_id=:profile")
    fun changes(profile: String): Flow<Long>
    @Query("SELECT * FROM track_metadata_projection WHERE server_profile_id=:profile AND local_user_track_ref_id IN (:tracks)")
    suspend fun forTracks(profile: String, tracks: List<String>): List<TrackMetadataEntity>

    @Query("""
        SELECT m.local_user_track_ref_id AS track,
            (SELECT a.content_uri FROM local_audio_state a WHERE a.local_user_track_ref_id = m.local_user_track_ref_id
             AND a.status = 'AVAILABLE' AND a.content_uri IS NOT NULL ORDER BY a.updated_at_ms DESC LIMIT 1) AS uri
        FROM track_metadata_projection m
        WHERE m.server_profile_id = :profile AND m.local_user_track_ref_id > :after AND uri IS NOT NULL
          AND CASE WHEN json_valid(m.payload_json) THEN
              json_extract(m.payload_json, '$.local_reader_version') BETWEEN 1 AND :version - 1 ELSE 0 END
          AND EXISTS (SELECT 1 FROM library_entry l WHERE l.server_profile_id = m.server_profile_id
              AND l.local_user_track_ref_id = m.local_user_track_ref_id AND l.removed_at_ms IS NULL)
        ORDER BY track LIMIT :limit
    """)
    suspend fun olderLocalTags(profile: String, after: String, version: Int, limit: Int): List<LocalTagSource>

    @Query(WAVE_METADATA + " AND m.local_user_track_ref_id IN (:tracks)")
    suspend fun waveMetadata(profile: String, tracks: List<String>): List<WaveMetadataRow>

    @Query(WAVE_METADATA + """
          AND m.local_user_track_ref_id > :afterTrackId
          AND EXISTS (SELECT 1 FROM library_entry l
                      WHERE l.server_profile_id = m.server_profile_id
                        AND l.local_user_track_ref_id = m.local_user_track_ref_id AND l.removed_at_ms IS NULL)
          AND CASE WHEN json_valid(m.payload_json) THEN
              json_type(m.payload_json, '$.fields.genres') = 'array'
              AND json_array_length(m.payload_json, '$.fields.genres') > 0
              OR json_type(m.payload_json, '$.fields.moods') = 'array' AND json_array_length(m.payload_json, '$.fields.moods') > 0
              OR json_type(m.payload_json, '$.qa167_v1.tags') = 'array' AND json_array_length(m.payload_json, '$.qa167_v1.tags') > 0
          ELSE 0 END
        ORDER BY m.local_user_track_ref_id LIMIT :limit
    """)
    suspend fun taggedLibraryTracks(profile: String, afterTrackId: String, limit: Int): List<WaveMetadataRow>
    @Query(LIBRARY_MEMBERSHIP + """
        SELECT m.local_user_track_ref_id AS localUserTrackRefId, m.payload_json AS payloadJson,
               u.local_recording_id AS localRecordingId, u.raw_title AS rawTitle,
               u.raw_artist AS rawArtist, u.raw_duration_ms AS rawDurationMs,
               COALESCE(members.added_at_ms, u.created_at_ms) AS addedAtMs,
               m.updated_at_ms AS metadataUpdatedAtMs
        FROM track_metadata_projection m
        JOIN user_track_ref u ON u.local_user_track_ref_id=m.local_user_track_ref_id AND u.server_profile_id=m.server_profile_id
        LEFT JOIN members ON members.local_user_track_ref_id = u.local_user_track_ref_id
        WHERE (:personal=0 OR members.local_user_track_ref_id IS NOT NULL) AND m.server_profile_id=:profileId AND m.local_user_track_ref_id>:afterTrackId AND u.deleted_at_ms IS NULL
        ORDER BY m.local_user_track_ref_id ASC LIMIT :limit
    """)
    suspend fun albumSourcesPage(profileId: String, afterTrackId: String, limit: Int, personal: Boolean = true): List<MetadataAlbumSourceRow>
    @Query("""SELECT u.local_user_track_ref_id AS localUserTrackRefId, m.payload_json AS payloadJson,
        u.local_recording_id AS localRecordingId, u.raw_title AS rawTitle, u.raw_artist AS rawArtist,
        u.raw_duration_ms AS rawDurationMs, u.created_at_ms AS addedAtMs, m.updated_at_ms AS metadataUpdatedAtMs
        FROM user_track_ref u JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)
        WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL AND u.local_user_track_ref_id IN (:ids)
            AND json_type(m.payload_json,'$.album_group_v1')='object'""")
    suspend fun artistAlbumSources(profile: String, ids: List<String>): List<MetadataAlbumSourceRow>

    @Query("SELECT * FROM metadata_artwork_cache WHERE server_profile_id=:profile AND sha256=:sha")
    suspend fun artwork(profile: String, sha: String): MetadataArtworkEntity?
    @Query("SELECT a.* FROM metadata_artwork_cache a JOIN track_metadata_projection m ON m.server_profile_id=a.server_profile_id AND m.artwork_sha256=a.sha256 WHERE m.server_profile_id=:profile AND m.local_user_track_ref_id=:track")
    fun observeArtwork(profile: String, track: String): Flow<MetadataArtworkEntity?>
    @Query(OFFLINE_REFS + " SELECT m.* " + MISSING_ARTWORK + " ORDER BY m.local_user_track_ref_id ASC LIMIT :limit OFFSET :offset")
    suspend fun missingArtwork(profile: String, lowerSha: String, upperSha: String, limit: Int, offset: Int = 0): List<TrackMetadataEntity>
    @Query(OFFLINE_REFS + " SELECT COUNT(*) " + MISSING_ARTWORK)
    suspend fun missingArtworkCount(profile: String, lowerSha: String, upperSha: String): Int

    @Query(OFFLINE_REFS + """, protected_tracks AS (
        SELECT * FROM offline
        UNION
        SELECT COALESCE(s.server_profile_id,'legacy-unscoped'), e.local_user_track_ref_id
        FROM queue_snapshot s JOIN queue_entry e ON e.queue_snapshot_id=s.queue_snapshot_id AND e.queue_entry_id=s.current_entry_id
        WHERE s.active_slot='ACTIVE'
    )
    SELECT u.server_profile_id AS profile, m.artwork_sha256 AS sha,
        CASE WHEN json_valid(m.payload_json) THEN json_extract(m.payload_json,'$.catalog_artist_image_v1.sha256') END AS portrait,
        """ + COVER_RELEASE + """ AS releaseMbid
    FROM protected_tracks p CROSS JOIN user_track_ref u USING(server_profile_id,local_user_track_ref_id)
    LEFT JOIN track_metadata_projection m USING(server_profile_id,local_user_track_ref_id)""")
    suspend fun protectedArtwork(): List<ArtworkReference>

    // A selected edition can hide the original embedded picture without replacing it.
    @Query("""SELECT server_profile_id AS profile, CASE WHEN json_valid(payload_json) THEN
        COALESCE(json_extract(payload_json,'$.local_artwork_sha256'),
            CASE WHEN json_extract(payload_json,'$.state')='LOCAL' THEN artwork_sha256 END)
        END AS sha FROM track_metadata_projection
        WHERE instr(payload_json,'local_artwork_sha256')>0 OR instr(payload_json,'"LOCAL"')>0""")
    suspend fun embeddedArtwork(): List<EmbeddedArtwork>

    @Query("""
        SELECT DISTINCT u.local_user_track_ref_id FROM download_intent d CROSS JOIN user_track_ref u USING(local_user_track_ref_id)
        LEFT JOIN track_metadata_projection m ON m.server_profile_id=u.server_profile_id AND m.local_user_track_ref_id=u.local_user_track_ref_id
        LEFT JOIN metadata_artwork_cache a ON a.server_profile_id=m.server_profile_id AND a.sha256=m.artwork_sha256
        WHERE COALESCE(d.server_profile_id,'legacy-unscoped')=:profile AND u.server_profile_id=:profile
          AND d.state NOT IN ('FAILED','CANCELLED','CANCELED')
          AND u.local_user_track_ref_id>:after AND u.deleted_at_ms IS NULL
          AND a.sha256 IS NULL AND (m.local_user_track_ref_id IS NULL AND u.server_user_track_ref_id IS NOT NULL
              OR (""" + COVER_RELEASE + """) IS NOT NULL)
        ORDER BY u.local_user_track_ref_id LIMIT :limit""")
    suspend fun offlineCoverTargets(profile: String, after: String, limit: Int): List<String>

    @Query("SELECT * FROM metadata_artwork_cache")
    suspend fun artworkIndex(): List<MetadataArtworkEntity>

    @Query("DELETE FROM metadata_artwork_cache WHERE server_profile_id=:profile AND sha256 IN (:hashes)")
    suspend fun forgetArtwork(profile: String, hashes: List<String>): Int
}
