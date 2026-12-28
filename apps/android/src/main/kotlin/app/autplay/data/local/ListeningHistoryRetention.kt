package app.autplay.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL

internal const val RETAINED_LISTENING_EVENTS = 100
private const val RECOMMENDATION_WINDOW_MS = 30L * 86_400_000L

/** Qualifying clip listens outlive the 100-row history without entering the taste or skip feeds. */
@Entity(
    tableName = "moment_release_listen",
    primaryKeys = ["listening_event_id"],
    indices = [Index(value = ["server_profile_id", "started_at_ms"], name = "moment_release_profile_time")],
)
data class MomentReleaseListen(
    @ColumnInfo(name = "listening_event_id") val event: String,
    @ColumnInfo(name = "server_profile_id") val profile: String,
    @ColumnInfo(name = "local_user_track_ref_id") val ref: String,
    @ColumnInfo(name = "started_at_ms") val startedAtMs: Long,
)

internal object MomentReleaseMigration : Migration(35, 36) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // Earlier events cannot distinguish an explicit privacy choice from automatic clip isolation.
        connection.execSQL("""CREATE TABLE moment_release_listen (
            listening_event_id TEXT NOT NULL PRIMARY KEY, server_profile_id TEXT NOT NULL,
            local_user_track_ref_id TEXT NOT NULL, started_at_ms INTEGER NOT NULL)""")
        connection.execSQL("CREATE INDEX moment_release_profile_time ON moment_release_listen(server_profile_id, started_at_ms)")
    }
}

/** Only evicted listens eligible for taste. Event IDs preserve order and deduplicate portable copies. */
@Entity(
    tableName = "recommendation_listen",
    primaryKeys = ["server_profile_id", "listening_event_id"],
    indices = [
        Index(value = ["server_profile_id", "local_user_track_ref_id", "started_at_ms"], name = "recommendation_listen_track"),
        Index(value = ["started_at_ms"], name = "recommendation_listen_expiry"),
        Index(value = ["server_profile_id", "started_at_ms", "listening_event_id"], name = "recommendation_listen_order"),
    ],
)
data class RecommendationListen(
    @ColumnInfo(name = "server_profile_id") val profileId: String,
    @ColumnInfo(name = "listening_event_id") val eventId: String,
    @ColumnInfo(name = "local_user_track_ref_id") val trackRefId: String,
    @ColumnInfo(name = "server_recording_id") val recordingId: String?,
    @ColumnInfo(name = "started_at_ms") val startedAtMs: Long,
    @ColumnInfo(name = "played_ms") val playedMs: Long,
    @ColumnInfo(name = "completion_ratio") val completionRatio: Double?,
    @ColumnInfo(name = "session_start_position_ms") val startPositionMs: Long?,
    @ColumnInfo(name = "event_origin") val origin: String,
    @ColumnInfo(name = "variation_surface") val surface: String?,
    @ColumnInfo(name = "variation_kind") val kind: String?,
    @ColumnInfo(name = "break_after", defaultValue = "0") val breakAfter: Boolean = false,
    @ColumnInfo(name = "track_duration_ms") val durationMs: Long? = null,
    @ColumnInfo(name = "wave_activity_id") val waveActivityId: String? = null,
    @ColumnInfo(name = "wave_session_id") val waveSessionId: String? = null,
    @ColumnInfo(name = "wave_metadata_revision") val waveMetadataRevision: Long? = null,
    @ColumnInfo(name = "wave_end_reason") val waveEndReason: String? = null,
)

private const val TASTE_COLUMNS = """
    server_profile_id, listening_event_id, local_user_track_ref_id, server_recording_id, started_at_ms,
    played_ms, completion_ratio, session_start_position_ms, event_origin, variation_surface, variation_kind
"""

private const val ACTIVITY_COLUMNS = ", wave_activity_id, wave_session_id, wave_metadata_revision, wave_end_reason"
private const val RECENT_TASTE_FIELDS = """
    SELECT server_profile_id, listening_event_id, local_user_track_ref_id, server_recording_id, started_at_ms,
           played_ms, completion_ratio, session_start_position_ms, event_origin,
           coalesce(variation_surface, CASE WHEN event_origin = 'RECOMMENDED' AND json_valid(recommendation_attribution_json)
               THEN CASE json_extract(recommendation_attribution_json, '$.surface')
                 WHEN 'home' THEN 'home' WHEN 'offline_pack' THEN 'home' WHEN 'personal_wave' THEN 'personal_wave' END END)
               AS variation_surface, variation_kind
"""
private const val ELIGIBLE_LISTENS = " FROM listening_event WHERE excluded_from_taste = 0"

// Match ActivityListening.penalty for named waves. Keep these events in the journal and
// activity history, but never turn their local penalty into a global skip or repeat veto.
private const val REPEAT_OUTCOME = """
    (wave_activity_id IS NULL OR wave_end_reason IS NOT 'MANUAL_NEXT' OR
        CASE WHEN track_duration_ms > 0 THEN played_ms * 10 >= track_duration_ms * 7
             ELSE played_ms >= 10000 END)
"""
// Recent tracks still cool down after a themed session. The wheel may also rank its own cards.
internal const val RECENT_WAVE_LISTENS = """
    ($RECENT_TASTE_FIELDS $ELIGIBLE_LISTENS AND played_ms > 0 AND $REPEAT_OUTCOME
     UNION ALL SELECT $TASTE_COLUMNS FROM recommendation_listen WHERE played_ms > 0 AND $REPEAT_OUTCOME)
"""

// Explicit preferences live separately. Never infer a lasting preference from a named queue.
internal const val RECOMMENDATION_OUTCOMES = """
    ($RECENT_TASTE_FIELDS, wave_end_reason $ELIGIBLE_LISTENS AND wave_activity_id IS NULL
     UNION ALL SELECT $TASTE_COLUMNS, wave_end_reason FROM recommendation_listen WHERE wave_activity_id IS NULL)
"""
internal const val RECOMMENDATION_LISTENS = "(SELECT * FROM $RECOMMENDATION_OUTCOMES WHERE played_ms > 0)"

// Private and themed listens interrupt a consecutive pair, even after compaction.
internal const val RECOMMENDATION_SEQUENCE = """
    (SELECT $TASTE_COLUMNS, (excluded_from_taste OR wave_activity_id IS NOT NULL) AS excluded_from_taste,
            excluded_from_taste AS break_after FROM listening_event
     UNION ALL SELECT $TASTE_COLUMNS, (wave_activity_id IS NOT NULL) AS excluded_from_taste,
            break_after FROM recommendation_listen)
"""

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
    @ColumnInfo(name = "wave_activity_id") val waveActivityId: String? = null,
    @ColumnInfo(name = "wave_session_id") val waveSessionId: String? = null,
    @ColumnInfo(name = "wave_metadata_revision") val waveMetadataRevision: Long? = null,
    @ColumnInfo(name = "wave_end_reason") val waveEndReason: String? = null,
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
        installHistoryRetention(connection, retainRecommendations = false)
    }
}

internal object RecommendationHistoryMigration : Migration(24, 25) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // The last 100 events remain queryable. Older totals have no taste-exclusion flag.
        connection.execSQL("""
            CREATE TABLE recommendation_listen (
                server_profile_id TEXT NOT NULL, listening_event_id TEXT NOT NULL, local_user_track_ref_id TEXT NOT NULL,
                server_recording_id TEXT, started_at_ms INTEGER NOT NULL, played_ms INTEGER NOT NULL, completion_ratio REAL,
                session_start_position_ms INTEGER, event_origin TEXT NOT NULL, variation_surface TEXT, variation_kind TEXT,
                break_after INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY(server_profile_id, listening_event_id)
            )
        """.trimIndent())
        connection.execSQL("CREATE INDEX recommendation_listen_track ON recommendation_listen(server_profile_id, local_user_track_ref_id, started_at_ms)")
        connection.execSQL("CREATE INDEX recommendation_listen_expiry ON recommendation_listen(started_at_ms)")
        connection.execSQL("CREATE INDEX recommendation_listen_order ON recommendation_listen(server_profile_id, started_at_ms, listening_event_id)")
        connection.execSQL("DROP TRIGGER IF EXISTS listening_history_after_insert")
        connection.execSQL("DROP TRIGGER IF EXISTS listening_history_after_move")
        installHistoryRetention(connection)
    }
}

internal object WaveHistoryMigration : Migration(27, 28) {
    override suspend fun migrate(connection: SQLiteConnection) {
        for (table in listOf("recommendation_listen", "portable_listening_pending")) {
            connection.execSQL("ALTER TABLE $table ADD COLUMN wave_activity_id TEXT")
            connection.execSQL("ALTER TABLE $table ADD COLUMN wave_session_id TEXT")
            connection.execSQL("ALTER TABLE $table ADD COLUMN wave_metadata_revision INTEGER")
            connection.execSQL("ALTER TABLE $table ADD COLUMN wave_end_reason TEXT")
        }
        connection.execSQL("ALTER TABLE recommendation_listen ADD COLUMN track_duration_ms INTEGER")
        // Earlier portable documents did not accept wave_activity. No historical tags are inferred.
        connection.execSQL("ALTER TABLE portable_account_record ADD COLUMN wave_started_at_ms INTEGER")
        connection.execSQL("CREATE INDEX portable_wave_time ON portable_account_record(account_id, wave_started_at_ms)")
        // A 1.1.6 client may have advanced past a listen whose optional keys were hidden.
        // Re-read the active window with a day of clock margin. Never skip an older cursor.
        connection.execSQL("""
            UPDATE portable_account_cursor
            SET cursor_time=strftime('%Y-%m-%dT%H:%M:%SZ','now','-31 days'),
                cursor_id='00000000-0000-0000-0000-000000000000', complete=0
            WHERE source IN ('remote:history','remote:records')
                AND julianday(cursor_time) > julianday('now','-31 days')
        """.trimIndent())
        connection.execSQL("DROP TRIGGER IF EXISTS listening_history_after_insert")
        connection.execSQL("DROP TRIGGER IF EXISTS listening_history_after_move")
        installHistoryRetention(connection, retainActivities = true)
    }
}

internal fun installHistoryRetention(
    connection: SQLiteConnection, retainRecommendations: Boolean = true, retainActivities: Boolean = false,
) {
    // Migration performs the bulk reduction. Each subsequent write can evict at most one row.
    val oldest = """
        listening_event_id = (
            SELECT listening_event_id FROM listening_event WHERE server_profile_id = NEW.server_profile_id
            ORDER BY started_at_ms, listening_event_id LIMIT 1
        )
    """.trimIndent()
    val waveFields = if (retainActivities) ACTIVITY_COLUMNS else ""
    val outcomeFields = if (retainActivities) ", track_duration_ms$waveFields" else ""
    val recommendations = if (retainRecommendations) """
        DELETE FROM recommendation_listen WHERE started_at_ms <= NEW.created_at_ms - $RECOMMENDATION_WINDOW_MS;
        UPDATE recommendation_listen SET break_after = 1
        WHERE server_profile_id = NEW.server_profile_id AND listening_event_id = (
            SELECT listening_event_id FROM recommendation_listen
            WHERE server_profile_id = NEW.server_profile_id AND played_ms > 0
              AND (started_at_ms, listening_event_id) < (
                  SELECT started_at_ms, listening_event_id FROM listening_event
                  WHERE ($oldest) AND excluded_from_taste = 1 AND played_ms > 0
              )
            ORDER BY started_at_ms DESC, listening_event_id DESC LIMIT 1
        );
        INSERT INTO recommendation_listen ($TASTE_COLUMNS$outcomeFields)
        $RECENT_TASTE_FIELDS$outcomeFields$ELIGIBLE_LISTENS AND ($oldest) AND started_at_ms > NEW.created_at_ms - $RECOMMENDATION_WINDOW_MS
        ON CONFLICT(server_profile_id, listening_event_id) DO NOTHING;
    """ else ""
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
                $recommendations
                ${accumulateListens(oldest)};
                ${queuePortableListens(oldest, waveFields)};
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

private fun queuePortableListens(where: String, waveFields: String = "") = """
    INSERT INTO portable_listening_pending (
        server_profile_id, listening_event_id, local_user_track_ref_id, started_at_ms, played_ms,
        track_duration_ms, excluded_from_taste, event_origin, context, created_at_ms$waveFields
    )
    SELECT server_profile_id, listening_event_id, local_user_track_ref_id, started_at_ms, played_ms,
        track_duration_ms, excluded_from_taste, event_origin, context, created_at_ms$waveFields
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
