package app.autplay.data.local.dao

data class HomeVaultReleaseRow(
    val mbid: String, val editionId: String?, val metadata: String?, val trackRef: String? = null,
)

// Both personal saves and automatic deliveries require the same live Vault evidence.
internal const val HOME_VAULT_RELEASES = """
    WITH vault AS (
        SELECT u.local_user_track_ref_id AS ref, u.server_recording_id AS recording
        FROM user_track_ref u JOIN library_entry l USING(server_profile_id, local_user_track_ref_id)
        WHERE u.server_profile_id = :profile AND u.deleted_at_ms IS NULL
          AND u.server_user_track_ref_id IS NOT NULL AND u.server_recording_id IS NOT NULL
          AND u.resolution_status = 'RESOLVED' AND l.server_library_entry_id IS NOT NULL
          AND l.removed_at_ms IS NULL AND l.availability_status = 'VAULT'
    )
    SELECT DISTINCT e.releaseMbid AS mbid, e.releaseId AS editionId, NULL AS metadata, v.ref AS trackRef
    FROM catalog_edition_track e JOIN vault v ON v.recording = e.recordingId
    WHERE e.profile = :profile AND e.deleted = 0 AND e.releaseMbid IN (:mbids)
      AND NOT EXISTS (
          SELECT 1 FROM catalog_edition_track sibling
          WHERE sibling.profile = e.profile AND sibling.releaseId = e.releaseId
            AND sibling.deleted = 0 AND sibling.releaseMbid IS NOT e.releaseMbid
      )
    UNION ALL
    SELECT json_extract(m.payload_json, '$.album_group_v1.release_id'), NULL, m.payload_json, v.ref
    FROM track_metadata_projection m JOIN vault v ON v.ref = m.local_user_track_ref_id
    WHERE m.server_profile_id = :profile AND CASE WHEN json_valid(m.payload_json)
        THEN json_extract(m.payload_json, '$.album_group_v1.release_id') IN (:mbids) ELSE 0 END
"""
