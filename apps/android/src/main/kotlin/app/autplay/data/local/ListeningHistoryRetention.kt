package app.autplay.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal const val RETAINED_LISTENING_EVENTS = 100

/** Counts and duration of evicted listens, grouped by the track identity used for ranking. */
@Entity(tableName = "listening_track_totals", primaryKeys = ["server_profile_id", "local_user_track_ref_id", "server_recording_key"])
data class ListeningTrackTotals(
    @ColumnInfo(name = "server_profile_id") val profileId: String,
    @ColumnInfo(name = "local_user_track_ref_id") val trackRefId: String,
    @ColumnInfo(name = "server_recording_key") val recordingKey: String,
    @ColumnInfo(name = "play_session_count") val plays: Long,
    @ColumnInfo(name = "listened_ms") val listenedMs: Long,
    @ColumnInfo(name = "last_started_at_ms") val lastStartedAtMs: Long,
)

/** Handoff to portable sync when a recent row is compacted before it was normalized. */
@Entity(tableName = "portable_listening_pending", primaryKeys = ["server_profile_id", "listening_event_id"])
data class PortableListeningPending(
    @ColumnInfo(name = "server_profile_id") val profileId: String,
    @ColumnInfo(name = "listening_event_id") val eventId: String,
    @ColumnInfo(name = "local_user_track_ref_id") val trackRefId: String,
    @ColumnInfo(name = "started_at_ms") val startedAtMs: Long,
    @ColumnInfo(name = "played_ms") val playedMs: Long,
    @ColumnInfo(name = "track_duration_ms") val durationMs: Long?,
    @ColumnInfo(name = "excluded_from_taste") val excluded: Boolean,
    @ColumnInfo(name = "event_origin") val origin: String,
    val context: String,
    @ColumnInfo(name = "created_at_ms") val createdAtMs: Long,
)

internal object ListeningHistoryRetentionMigration : Migration(21, 22) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("""
            CREATE TABLE listening_track_totals (
                server_profile_id TEXT NOT NULL, local_user_track_ref_id TEXT NOT NULL, server_recording_key TEXT NOT NULL,
                play_session_count INTEGER NOT NULL, listened_ms INTEGER NOT NULL, last_started_at_ms INTEGER NOT NULL,
                PRIMARY KEY(server_profile_id, local_user_track_ref_id, server_recording_key)
            )
        """.trimIndent())
        connection.execSQL("""
            CREATE TABLE portable_listening_pending (
                server_profile_id TEXT NOT NULL, listening_event_id TEXT NOT NULL, local_user_track_ref_id TEXT NOT NULL,
                started_at_ms INTEGER NOT NULL, played_ms INTEGER NOT NULL, track_duration_ms INTEGER,
                excluded_from_taste INTEGER NOT NULL, event_origin TEXT NOT NULL, context TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL, PRIMARY KEY(server_profile_id, listening_event_id)
            )
        """.trimIndent())
        connection.execSQL("CREATE INDEX index_listening_event_server_profile_id_started_at_ms_listening_event_id ON listening_event(server_profile_id, started_at_ms, listening_event_id)")
        connection.execSQL("""
            CREATE TEMP TABLE compacted_listens AS
            SELECT listening_event_id FROM (
                SELECT listening_event_id, row_number() OVER (
                    PARTITION BY server_profile_id ORDER BY started_at_ms DESC, listening_event_id DESC
                ) AS recent_rank FROM listening_event
            ) WHERE recent_rank > 100
        """.trimIndent())
        val compacted = "listening_event_id IN (SELECT listening_event_id FROM compacted_listens)"
        connection.execSQL(accumulateListens(compacted))
        connection.execSQL(queuePortableListens(compacted))
        // Schema 22 still requires a numeric sequence. Distinct local markers are
        // converted to NULL by 22→23, while positive server sequences stay intact.
        connection.execSQL(rememberAppliedListens(compacted, "-rowid"))
        connection.execSQL("DELETE FROM listening_event WHERE $compacted")
        connection.execSQL("DROP TABLE compacted_listens")
    }
}

internal object ListeningHistorySequenceMigration : Migration(22, 23) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("DROP TRIGGER IF EXISTS listening_history_after_insert")
        connection.execSQL("DROP TRIGGER IF EXISTS listening_history_after_move")
        connection.execSQL("""
            CREATE TABLE applied_server_event_new (
                server_profile_id TEXT NOT NULL, server_event_id TEXT NOT NULL,
                server_sequence INTEGER, applied_at_ms INTEGER NOT NULL,
                PRIMARY KEY(server_profile_id, server_event_id)
            )
        """.trimIndent())
        connection.execSQL("""
            INSERT INTO applied_server_event_new (server_profile_id, server_event_id, server_sequence, applied_at_ms)
            SELECT server_profile_id, server_event_id,
                CASE WHEN server_sequence > 0 THEN server_sequence END, applied_at_ms
            FROM applied_server_event
        """.trimIndent())
        connection.execSQL("DROP TABLE applied_server_event")
        connection.execSQL("ALTER TABLE applied_server_event_new RENAME TO applied_server_event")
        connection.execSQL("""
            CREATE UNIQUE INDEX index_applied_server_event_server_profile_id_server_sequence
            ON applied_server_event (server_profile_id, server_sequence)
        """.trimIndent())
        installHistoryRetention(connection)
    }
}

internal fun installHistoryRetention(connection: SQLiteConnection) {
    // Migration performs the bulk reduction. Each subsequent write can evict at most one row.
    val oldest = """
        listening_event_id = (
            SELECT listening_event_id FROM listening_event WHERE server_profile_id = NEW.server_profile_id
            ORDER BY started_at_ms, listening_event_id LIMIT 1
        )
    """.trimIndent()
    for ((name, operation, scopeChanged) in listOf(
        Triple("insert", "INSERT", ""),
        Triple("move", "UPDATE OF server_profile_id", "NEW.server_profile_id <> OLD.server_profile_id AND"),
    )) {
        connection.execSQL("""
            CREATE TRIGGER IF NOT EXISTS listening_history_after_$name AFTER $operation ON listening_event
            WHEN $scopeChanged EXISTS(
                SELECT 1 FROM listening_event WHERE server_profile_id = NEW.server_profile_id
                ORDER BY started_at_ms DESC, listening_event_id DESC LIMIT 1 OFFSET $RETAINED_LISTENING_EVENTS
            )
            BEGIN
                ${accumulateListens(oldest)};
                ${queuePortableListens(oldest)};
                ${rememberAppliedListens(oldest)};
                DELETE FROM listening_event WHERE $oldest;
            END
        """.trimIndent())
    }
}

private fun accumulateListens(where: String) = """
    INSERT INTO listening_track_totals (
        server_profile_id, local_user_track_ref_id, server_recording_key, play_session_count, listened_ms, last_started_at_ms
    )
    SELECT server_profile_id, local_user_track_ref_id, coalesce(server_recording_id, ''), count(*), sum(played_ms), max(started_at_ms)
    FROM listening_event WHERE ($where) AND played_ms > 0
    GROUP BY server_profile_id, local_user_track_ref_id, coalesce(server_recording_id, '')
    ON CONFLICT(server_profile_id, local_user_track_ref_id, server_recording_key) DO UPDATE SET
        play_session_count = play_session_count + excluded.play_session_count,
        listened_ms = listened_ms + excluded.listened_ms,
        last_started_at_ms = max(last_started_at_ms, excluded.last_started_at_ms)
"""

private fun queuePortableListens(where: String) = """
    INSERT INTO portable_listening_pending (
        server_profile_id, listening_event_id, local_user_track_ref_id, started_at_ms, played_ms,
        track_duration_ms, excluded_from_taste, event_origin, context, created_at_ms
    )
    SELECT server_profile_id, listening_event_id, local_user_track_ref_id, started_at_ms, played_ms,
        track_duration_ms, excluded_from_taste, event_origin, context, created_at_ms
    FROM listening_event WHERE ($where)
      AND EXISTS (
          SELECT 1 FROM portable_account_scope s WHERE s.profile_id = listening_event.server_profile_id
            AND listening_event.created_at_ms >= s.owner_since_ms
            AND NOT EXISTS (
                SELECT 1 FROM portable_listening_alias a
                WHERE a.account_id = s.account_id AND a.event_id = listening_event.listening_event_id
            )
      )
    ON CONFLICT(server_profile_id, listening_event_id) DO NOTHING
"""

// Local listens do not have a server sequence. Use an explicit UPSERT action so
// the conflict policy of the outer Room insert cannot make an existing marker fatal.
private fun rememberAppliedListens(where: String, sequence: String = "NULL") = """
    INSERT INTO applied_server_event(server_profile_id, server_event_id, server_sequence, applied_at_ms)
    SELECT server_profile_id, listening_event_id, $sequence, created_at_ms FROM listening_event WHERE ($where)
      AND server_profile_id <> 'legacy-unscoped'
    ON CONFLICT(server_profile_id, server_event_id) DO NOTHING
"""
