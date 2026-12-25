package app.autplay.data.local

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import java.util.UUID

/** MANUAL also covers saved shares and imports. Only recover titles attested by local writes. */
internal object PlaylistNameMigration : Migration(28, 29) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE playlist ADD COLUMN owner_named INTEGER NOT NULL DEFAULT 0")
        connection.execSQL("""CREATE TABLE wave_suitability (
            server_profile_id TEXT NOT NULL, local_user_track_ref_id TEXT NOT NULL,
            theme TEXT NOT NULL, fits INTEGER NOT NULL,
            PRIMARY KEY(server_profile_id, local_user_track_ref_id, theme),
            FOREIGN KEY(local_user_track_ref_id) REFERENCES user_track_ref(local_user_track_ref_id) ON DELETE CASCADE
        )""")
        connection.execSQL("CREATE INDEX index_wave_suitability_local_user_track_ref_id ON wave_suitability(local_user_track_ref_id)")
        // The standalone outbox and the device journal may both contain the same change.
        // Imported lists have a deterministic creation ID, even when every track was already local.
        val known = mutableSetOf<String>()
        connection.prepare("""
            WITH changes(id, profile, change_id, kind, payload) AS (
                SELECT j.aggregate_local_id, j.server_profile_id, coalesce(o.local_change_id,j.event_id),
                       j.event_type, j.payload_json
                FROM offline_journal_event j LEFT JOIN local_mutation_outbox o ON o.materialized_event_id=j.event_id
                WHERE j.aggregate_type='PLAYLIST'
                UNION ALL
                SELECT aggregate_local_id, 'legacy-unscoped', local_change_id, event_type, payload_json
                FROM local_mutation_outbox WHERE aggregate_type='PLAYLIST'
            ), names AS (
                SELECT id, profile, change_id, kind,
                    CASE WHEN json_valid(payload) THEN json_extract(payload,'$.name') END AS title
                FROM changes WHERE kind IN ('PLAYLIST_CREATED','PLAYLIST_METADATA_PATCHED')
            )
            SELECT p.local_playlist_id, c.change_id, c.title = p.name
            FROM playlist p JOIN names c ON c.id=p.local_playlist_id AND c.profile=p.server_profile_id
            WHERE p.deleted_at_ms IS NULL AND p.playlist_type='MANUAL'
              AND c.kind='PLAYLIST_CREATED' AND c.title IS NOT NULL AND (
                c.title=p.name OR EXISTS (
                    SELECT 1 FROM names n WHERE n.id=c.id AND n.profile=c.profile
                    AND n.kind='PLAYLIST_METADATA_PATCHED' AND n.title=p.name
                )
              )
        """.trimIndent()).use { rows ->
            while (rows.step()) {
                val id = rows.getText(0)
                val event = rows.getText(1)
                // The two local editors in v28 used random IDs and the chooser's "create" ID.
                val chosen = UUID.nameUUIDFromBytes("playlist:$id:create".toByteArray()).toString()
                if (rows.getInt(2) == 0 || event == chosen ||
                    runCatching { UUID.fromString(event).version() }.getOrNull() == 4) known.add(id)
            }
        }
        connection.prepare("UPDATE playlist SET owner_named=1 WHERE local_playlist_id=?").use { update ->
            for (id in known) {
                update.bindText(1, id)
                update.step()
                update.reset()
            }
        }
    }
}
