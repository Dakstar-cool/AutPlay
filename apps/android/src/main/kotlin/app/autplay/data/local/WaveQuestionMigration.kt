package app.autplay.data.local

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal object WaveQuestionMigration : Migration(30, 31) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE wave_suitability RENAME TO wave_suitability_v30")
        connection.execSQL("""CREATE TABLE wave_suitability (
            server_profile_id TEXT NOT NULL, local_user_track_ref_id TEXT NOT NULL,
            theme TEXT NOT NULL, choice TEXT NOT NULL, recording_key TEXT, event_id TEXT,
            answered_at_ms INTEGER, shown_at_ms INTEGER, algorithm_version TEXT, queue_position INTEGER,
            PRIMARY KEY(server_profile_id, local_user_track_ref_id, theme),
            FOREIGN KEY(local_user_track_ref_id) REFERENCES user_track_ref(local_user_track_ref_id) ON DELETE CASCADE
        )""")
        connection.execSQL("""INSERT INTO wave_suitability (server_profile_id, local_user_track_ref_id, theme, choice)
            SELECT server_profile_id, local_user_track_ref_id, theme,
                CASE WHEN fits = 1 THEN 'STRONG' ELSE 'NO' END FROM wave_suitability_v30""")
        connection.execSQL("DROP TABLE wave_suitability_v30")
        connection.execSQL("CREATE INDEX index_wave_suitability_local_user_track_ref_id ON wave_suitability(local_user_track_ref_id)")
        connection.execSQL("""CREATE TABLE wave_question (
            server_profile_id TEXT NOT NULL PRIMARY KEY, queue_snapshot_id TEXT NOT NULL,
            eligible_queues INTEGER NOT NULL, shown_count INTEGER NOT NULL, answered_count INTEGER NOT NULL,
            queue_entry_id TEXT, local_user_track_ref_id TEXT, recording_key TEXT, theme TEXT NOT NULL,
            queue_position INTEGER, shown_at_ms INTEGER, dismissed INTEGER NOT NULL,
            FOREIGN KEY(local_user_track_ref_id) REFERENCES user_track_ref(local_user_track_ref_id) ON DELETE CASCADE
        )""")
        connection.execSQL("CREATE INDEX index_wave_question_local_user_track_ref_id ON wave_question(local_user_track_ref_id)")
    }
}
