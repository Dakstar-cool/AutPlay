package app.autplay.data.local

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal object WaveQuestionDisplayMigration : Migration(32, 33) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("""CREATE TABLE wave_question_display (
            server_profile_id TEXT NOT NULL PRIMARY KEY, local_user_track_ref_id TEXT NOT NULL,
            recording_key TEXT NOT NULL,
            FOREIGN KEY(local_user_track_ref_id) REFERENCES user_track_ref(local_user_track_ref_id) ON DELETE CASCADE
        )""")
        connection.execSQL("CREATE INDEX index_wave_question_display_local_user_track_ref_id ON wave_question_display(local_user_track_ref_id)")
        // A quiet queue in v32 could retain the last visible recording, with no entry or position.
        // A scheduled but unseen entry cannot prove the identity of the previous impression.
        connection.execSQL("""INSERT INTO wave_question_display
            (server_profile_id, local_user_track_ref_id, recording_key)
            SELECT q.server_profile_id, q.local_user_track_ref_id, q.recording_key FROM wave_question q
            JOIN user_track_ref u ON u.local_user_track_ref_id = q.local_user_track_ref_id
                AND u.server_profile_id = q.server_profile_id AND u.deleted_at_ms IS NULL
            WHERE q.shown_count > 0
                AND q.recording_key = coalesce('s:' || u.server_recording_id, 'l:' || u.local_recording_id,
                    'r:' || u.local_user_track_ref_id)
                AND ((q.shown_at_ms IS NOT NULL AND q.queue_entry_id IS NOT NULL AND q.queue_position BETWEEN 8 AND 10)
                    OR (q.shown_at_ms IS NULL AND q.queue_entry_id IS NULL AND q.queue_position IS NULL AND q.dismissed = 0))
        """)
    }
}
