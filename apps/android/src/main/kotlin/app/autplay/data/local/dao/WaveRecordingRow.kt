package app.autplay.data.local.dao

import androidx.room3.Embedded

data class RecentlyPlayedWaveRecording(
    @Embedded val recording: WaveRecordingRow,
    val lastPlayedAtMs: Long,
)

data class VariationOutcomeRow(val refId: String, val kind: String?, val surface: String?, val plays: Long, val skips: Long)

data class WaveDurationRow(val refId: String, val durationMs: Long?)

internal const val WAVE_RECORDINGS = """
    SELECT u.local_user_track_ref_id AS refId,
           CASE json_type(m.payload_json, '$.fields.title')
               WHEN 'text' THEN json_extract(m.payload_json, '$.fields.title')
               WHEN 'null' THEN NULL ELSE COALESCE(r.title, u.raw_title) END AS title,
           CASE json_type(m.payload_json, '$.fields.artist')
               WHEN 'text' THEN json_extract(m.payload_json, '$.fields.artist')
               WHEN 'null' THEN NULL ELSE COALESCE(r.display_artist, u.raw_artist) END AS artist,
           r.recording_kind AS recordingKind, r.version_text AS versionText,
           json_extract(m.payload_json, '$.fields.mb_recording_id') AS recordingMbid,
           json_extract(m.payload_json, '$.musicbrainz_performance_v1.work_id') AS workMbid,
           CASE WHEN json_extract(m.payload_json, '$.fields.mb_recording_id') =
                     json_extract(m.payload_json, '$.musicbrainz_performance_v1.recording_id')
                THEN json_extract(m.payload_json, '$.musicbrainz_performance_v1.role') END AS performanceRole,
           json_extract(m.payload_json, '$.musicbrainz_performance_v1.original_recording_id') AS originalRecordingMbid,
           COALESCE(u.server_recording_id, r.server_recording_id, u.local_recording_id) AS catalogRecordingId,
           coalesce(json_extract(m.payload_json, '$.musicbrainz_performance_v1.live'), 0) AS livePerformance,
           (SELECT n.server_artist_id
            FROM catalog_artist_credit_link l
            JOIN artist_credit_projection c ON c.server_profile_id = l.server_profile_id
                AND c.server_artist_credit_id = l.server_artist_credit_id AND c.deleted_at_ms IS NULL
            JOIN artist_credit_name_projection n ON n.server_profile_id = c.server_profile_id
                AND n.server_artist_credit_id = c.server_artist_credit_id
            JOIN artist_projection a ON a.server_profile_id = n.server_profile_id
                AND a.server_artist_id = n.server_artist_id AND a.deleted_at_ms IS NULL
            WHERE l.server_profile_id = u.server_profile_id AND l.subject_type = 'RECORDING'
              AND l.subject_server_id = u.server_recording_id AND l.deleted_at_ms IS NULL
              AND l.owner_scope_complete = 1 AND upper(n.role) NOT IN ('GUEST', 'FEATURED', 'FEATURING')
              AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o
                  WHERE o.server_profile_id = l.server_profile_id AND o.subject_type = l.subject_type
                    AND o.subject_server_id = l.subject_server_id AND o.owner_scope_id = l.owner_scope_id
                    AND o.owner_recording_id = u.server_recording_id)
            ORDER BY n.position, n.server_artist_id LIMIT 1) AS primaryArtistId
    FROM user_track_ref u
    LEFT JOIN recording_projection r ON r.local_recording_id = u.local_recording_id
    LEFT JOIN track_metadata_projection m ON m.local_user_track_ref_id = u.local_user_track_ref_id
        AND m.server_profile_id = u.server_profile_id AND json_valid(m.payload_json)
    """
