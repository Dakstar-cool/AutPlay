package app.autplay.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import androidx.room3.Upsert
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import app.autplay.data.local.entity.PlaylistEntity

/** Ownership aliases are immutable; disconnecting a server never removes an account's records. */
@Entity(tableName = "portable_account_scope", indices = [Index(value = ["account_id"])])
data class PortableAccountScopeEntity(@PrimaryKey @ColumnInfo(name = "profile_id") val profileId: String,
    @ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "owner_since_ms", defaultValue = "0") val ownerSinceMs: Long = 0)

@Entity(tableName = "portable_account_record", primaryKeys = ["account_id", "record_id"],
    indices = [Index(value = ["account_id", "revision"]), Index(value = ["account_id", "kind", "record_id"]),
        Index(value = ["account_id", "wave_started_at_ms"], name = "portable_wave_time")])
data class PortableAccountRecordEntity(@ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "record_id") val recordId: String, val kind: String,
    @ColumnInfo(name = "document_json") val documentJson: String,
    @ColumnInfo(name = "content_hash") val contentHash: String, val revision: Long,
    @ColumnInfo(name = "wave_started_at_ms") val waveStartedAtMs: Long? = null)

@Entity(tableName = "portable_listening_alias", primaryKeys = ["account_id", "event_id"],
    foreignKeys = [ForeignKey(entity = PortableAccountRecordEntity::class, parentColumns = ["account_id", "record_id"],
        childColumns = ["account_id", "record_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["account_id", "record_id"])])
data class PortableListeningAliasEntity(@ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "event_id") val eventId: String, @ColumnInfo(name = "record_id") val recordId: String)

@Entity(tableName = "portable_account_cursor", primaryKeys = ["account_id", "profile_id", "source"])
data class PortableAccountCursorEntity(@ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "profile_id") val profileId: String, val source: String,
    @ColumnInfo(name = "cursor_time") val cursorTime: String = "1970-01-01T00:00:00Z",
    @ColumnInfo(name = "cursor_id") val cursorId: String = "00000000-0000-0000-0000-000000000000",
    @ColumnInfo(name = "uploaded_revision") val uploadedRevision: Long = 0, val complete: Boolean = false)

@Entity(tableName = "portable_account_statistics", primaryKeys = ["account_id", "profile_id"])
data class PortableAccountStatisticsEntity(@ColumnInfo(name = "account_id") val accountId: String,
    @ColumnInfo(name = "profile_id") val profileId: String,
    @ColumnInfo(name = "document_json") val documentJson: String,
    @ColumnInfo(name = "through_ms") val throughMs: Long)

data class PortableLocalListeningRow(val eventId: String, val materializedEventId: String?, val trackKey: String,
    val title: String?, val artist: String?, val metadata: String?, val startedAtMs: Long, val playedMs: Long,
    val durationMs: Long?, val excluded: Boolean, val origin: String, val context: String, val updatedAtMs: Long,
    val waveActivityId: String? = null, val waveSessionId: String? = null,
    val waveMetadataRevision: Long? = null, val waveEndReason: String? = null)

data class PortableLocalPreferenceRow(val id: String, val trackKey: String, val title: String?, val artist: String?,
    val preference: String, val rating: Int?, val excluded: Boolean, val updatedAtMs: Long, val likedAtMs: Long? = null)
data class PortableTrackIdentity(val localId: String, val serverId: String)
data class PortableArtistAliasCandidate(val recordId: String, val artistId: String)
data class PortableTopArtist(
    @ColumnInfo(name = "artist_name") val artistName: String,
    @ColumnInfo(name = "play_session_count") val playSessionCount: Long,
    @ColumnInfo(name = "listened_ms") val listenedMs: Long,
    @ColumnInfo(name = "change_ms") val changeMs: Long?,
)
data class PortableLocalEntryRow(val id: String, val recordId: String, val playlistId: String, val trackKey: String, val title: String?,
    val artist: String?, val positionKey: String, val deleted: Boolean, val updatedAtMs: Long)

private const val PORTABLE_HISTORY_AVAILABLE = """
    SELECT EXISTS(SELECT 1 FROM portable_account_record WHERE account_id=:account AND kind='LISTENING')
        OR EXISTS(SELECT 1 FROM portable_account_cursor WHERE account_id=:account AND complete=1
            AND source IN ('remote:history', 'history-snapshot') AND (:profile IS NULL OR profile_id=:profile))
"""

@Dao
interface PortableAccountDao {
    @Query("SELECT * FROM portable_account_statistics WHERE account_id=:account AND profile_id=:profile")
    suspend fun statistics(account: String, profile: String): PortableAccountStatisticsEntity?
    @Upsert suspend fun putStatistics(row: PortableAccountStatisticsEntity)
    @Query("SELECT * FROM portable_account_statistics WHERE account_id=:account ORDER BY through_ms DESC,profile_id LIMIT 32")
    suspend fun allStatistics(account: String): List<PortableAccountStatisticsEntity>
    @Query("SELECT * FROM portable_account_scope WHERE profile_id=:profile") suspend fun scope(profile: String): PortableAccountScopeEntity?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun addScope(row: PortableAccountScopeEntity): Long
    @Query("SELECT * FROM portable_account_scope WHERE account_id=:account") suspend fun scopes(account: String): List<PortableAccountScopeEntity>
    @Query("SELECT * FROM portable_account_record WHERE account_id=:account AND record_id=:record") suspend fun record(account: String, record: String): PortableAccountRecordEntity?
    @Query("SELECT * FROM portable_account_record WHERE account_id=:account AND record_id IN (SELECT record_id FROM portable_listening_alias WHERE account_id=:account AND event_id IN (:events))")
    suspend fun listeningMatches(account: String, events: List<String>): List<PortableAccountRecordEntity>
    @Query("SELECT coalesce(max(revision),0) FROM portable_account_record WHERE account_id=:account") suspend fun latestRevision(account: String): Long
    @Query("SELECT coalesce(max(revision),0) FROM portable_account_record WHERE account_id=:account AND kind='LISTENING'")
    fun observeListeningRevision(account: String): kotlinx.coroutines.flow.Flow<Long>
    @Query(PORTABLE_HISTORY_AVAILABLE)
    fun observeHistoryAvailable(account: String, profile: String?): kotlinx.coroutines.flow.Flow<Boolean>
    @Query(PORTABLE_HISTORY_AVAILABLE)
    suspend fun historyAvailable(account: String, profile: String?): Boolean
    @Query("""
        WITH history AS (
            SELECT trim(json_extract(document_json,'$.artist')) AS artist,
                json_extract(document_json,'$.played_ms') AS played
            FROM portable_account_record
            WHERE account_id=:account AND kind='LISTENING' AND json_extract(document_json,'$.started_at_ms')<=:through
        )
        SELECT artist, sum(played) AS listenedMs FROM history
        WHERE played>0 AND nullif(artist,'') IS NOT NULL GROUP BY artist
    """)
    suspend fun releaseArtistTotals(account: String, through: Long): List<app.autplay.data.local.dao.ArtistListeningTotal>
    @Query("""SELECT EXISTS(SELECT 1 FROM portable_account_record WHERE account_id=:account)
        OR EXISTS(SELECT 1 FROM portable_account_statistics WHERE account_id=:account)
        OR EXISTS(SELECT 1 FROM portable_account_scope WHERE account_id=:account AND profile_id!='legacy-unscoped')
        OR EXISTS(SELECT 1 FROM user_track_ref WHERE server_profile_id='legacy-unscoped')
        OR EXISTS(SELECT 1 FROM playlist WHERE server_profile_id='legacy-unscoped')
        OR EXISTS(SELECT 1 FROM moment_playlist WHERE profile='legacy-unscoped')
        OR EXISTS(SELECT 1 FROM moment_entry WHERE profile='legacy-unscoped')
        OR EXISTS(SELECT 1 FROM listening_event WHERE server_profile_id='legacy-unscoped')
        OR EXISTS(SELECT 1 FROM local_import_job WHERE server_profile_id='legacy-unscoped')""")
    suspend fun hasDataBeforeLocalRemoval(account: String): Boolean
    @Query("DELETE FROM portable_account_scope WHERE account_id=:account AND profile_id='legacy-unscoped'")
    suspend fun removeEmptyLocalScope(account: String)
    @Query("DELETE FROM portable_account_cursor WHERE account_id=:account")
    suspend fun removeEmptyLocalCursors(account: String)
    @Upsert suspend fun putRecord(row: PortableAccountRecordEntity)
    @Upsert suspend fun putAliases(rows: List<PortableListeningAliasEntity>)
    @Query("DELETE FROM portable_account_record WHERE account_id=:account AND record_id IN (:records)") suspend fun removeMergedCopies(account: String, records: List<String>)
    @Query("""SELECT * FROM portable_account_record WHERE account_id=:account AND revision>:after
        AND kind NOT IN ('MOMENT_LIST','MOMENT_ENTRY','ARTIST_EXCLUSION')
        AND (kind='ARTIST_PREFERENCE')=:artistPreferences ORDER BY revision,record_id LIMIT :limit""")
    suspend fun uploadPage(account: String, after: Long, limit: Int, artistPreferences: Boolean): List<PortableAccountRecordEntity>
    @Query("""SELECT * FROM portable_account_record WHERE account_id=:account AND kind='ARTIST_EXCLUSION'
        AND revision>:after ORDER BY revision,record_id LIMIT 32""")
    suspend fun exclusionPage(account: String, after: Long): List<PortableAccountRecordEntity>
    @Query("""SELECT * FROM portable_account_record WHERE account_id=:account AND kind='LISTENING'
        AND wave_started_at_ms IS NOT NULL AND revision>:after AND revision<=:through ORDER BY revision LIMIT 32""")
    suspend fun pendingWavePage(account: String, after: Long, through: Long): List<PortableAccountRecordEntity>
    @Query("""SELECT * FROM portable_account_record WHERE account_id=:account AND kind='PREFERENCE'
        AND revision>:after AND revision<=:through AND json_type(document_json, '$.liked_at_ms')='integer'
        ORDER BY revision LIMIT 32""")
    suspend fun pendingLikeDatePage(account: String, after: Long, through: Long): List<PortableAccountRecordEntity>
    @Query("SELECT * FROM portable_account_record WHERE account_id=:account AND kind='ARTIST_PREFERENCE' ORDER BY record_id")
    fun observeArtistPreferences(account: String): kotlinx.coroutines.flow.Flow<List<PortableAccountRecordEntity>>
    @Query("""SELECT DISTINCT record.record_id AS recordId, substr(page.pageKey, -36) AS artistId
        FROM portable_account_record record JOIN catalog_page page ON page.profile=:profile
            AND page.pageKey GLOB ('ranking-v2:' || :account || ':*')
            AND length(page.pageKey)=length('ranking-v2:' || :account || ':')+36
            AND substr(page.pageKey, -36) NOT GLOB '*[^0-9a-f-]*'
            AND substr(page.pageKey, -36) LIKE '________-____-____-____-____________'
            AND json_valid(page.document)=1
        WHERE record.account_id=:account AND record.kind='ARTIST_PREFERENCE'
            AND json_extract(record.document_json, '$.artist_key')='mb:' || json_extract(page.document, '$.artist_mbid')
            AND coalesce(json_array_length(record.document_json, '$.artist_aliases'), 0)<32
            AND NOT EXISTS (SELECT 1 FROM json_each(record.document_json, '$.artist_aliases')
                WHERE value=:profile || '/' || substr(page.pageKey, -36))
        ORDER BY recordId, artistId LIMIT :limit""")
    suspend fun artistAliasCandidates(account: String, profile: String, limit: Int): List<PortableArtistAliasCandidate>
    @Query("""SELECT u.local_user_track_ref_id AS localId,
        coalesce(u.server_recording_id,u.server_user_track_ref_id) AS serverId
        FROM user_track_ref u JOIN portable_account_scope s ON s.profile_id=u.server_profile_id
        WHERE s.account_id=:account AND u.server_profile_id=:profile AND u.deleted_at_ms IS NULL
        AND u.local_user_track_ref_id IN (:keys)
        AND coalesce(u.server_recording_id,u.server_user_track_ref_id) IS NOT NULL""")
    suspend fun uploadTrackIdentities(account: String, profile: String, keys: List<String>): List<PortableTrackIdentity>
    @Query("SELECT * FROM portable_account_record WHERE account_id=:account AND kind=:kind AND record_id>:after ORDER BY record_id LIMIT :limit")
    suspend fun kindPage(account: String, kind: String, after: String, limit: Int): List<PortableAccountRecordEntity>
    @Query("SELECT * FROM portable_account_cursor WHERE account_id=:account AND profile_id=:profile AND source=:source")
    suspend fun cursor(account: String, profile: String, source: String): PortableAccountCursorEntity?
    @Upsert suspend fun putCursor(row: PortableAccountCursorEntity)
    @Query("SELECT * FROM portable_account_cursor WHERE account_id=:account AND profile_id=:profile")
    suspend fun cursors(account: String, profile: String): List<PortableAccountCursorEntity>
    @Query("SELECT * FROM portable_account_record WHERE account_id=:account AND kind='LISTENING' ORDER BY record_id")
    fun observeListening(account: String): kotlinx.coroutines.flow.Flow<List<PortableAccountRecordEntity>>
    @Query("""
        WITH history AS (
            SELECT nullif(trim(json_extract(document_json,'$.artist')), '') AS artist_name,
                json_extract(document_json,'$.started_at_ms') AS started_at,
                json_extract(document_json,'$.played_ms') AS played
            FROM portable_account_record WHERE account_id=:account AND kind='LISTENING'
        ), eligible AS (
            SELECT * FROM history WHERE played>0 AND started_at BETWEEN :previousStart AND :through
        )
        SELECT artist_name, sum(CASE WHEN started_at>=:currentStart THEN 1 ELSE 0 END) AS play_session_count,
            sum(CASE WHEN started_at>=:currentStart THEN played ELSE 0 END) AS listened_ms,
            CASE WHEN EXISTS (SELECT 1 FROM eligible WHERE started_at>=:previousStart AND started_at<:currentStart)
                AND sum(CASE WHEN started_at>=:previousStart THEN 1 ELSE 0 END)>=3
                THEN sum(CASE WHEN started_at>=:currentStart THEN played ELSE 0 END)
                    - sum(CASE WHEN started_at>=:previousStart AND started_at<:currentStart THEN played ELSE 0 END)
            END AS change_ms
        FROM eligible WHERE artist_name IS NOT NULL GROUP BY artist_name
        HAVING listened_ms > 0 ORDER BY listened_ms DESC, artist_name ASC LIMIT 5
    """)
    fun observeTopArtists(account: String, through: Long, currentStart: Long, previousStart: Long):
        kotlinx.coroutines.flow.Flow<List<PortableTopArtist>>
    @Query("""
        WITH retained AS (
            SELECT server_profile_id,listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,
                track_duration_ms,excluded_from_taste,event_origin,context,created_at_ms,
                wave_activity_id,wave_session_id,wave_metadata_revision,wave_end_reason
            FROM listening_event WHERE server_profile_id=:profile AND listening_event_id>:after
            UNION ALL
            SELECT server_profile_id,listening_event_id,local_user_track_ref_id,started_at_ms,played_ms,
                track_duration_ms,excluded_from_taste,event_origin,context,created_at_ms,
                wave_activity_id,wave_session_id,wave_metadata_revision,wave_end_reason
            FROM portable_listening_pending WHERE server_profile_id=:profile AND listening_event_id>:after
        ), sources AS (
            SELECT * FROM retained
            UNION ALL
            SELECT :profile,o.local_change_id,json_extract(o.payload_json,'$.local_user_track_ref_id'),
                json_extract(o.payload_json,'$.started_at_ms'),json_extract(o.payload_json,'$.played_ms'),
                json_extract(o.payload_json,'$.track_duration_ms'),json_extract(o.payload_json,'$.excluded_from_taste'),
                json_extract(o.payload_json,'$.event_origin'),json_extract(o.payload_json,'$.context'),o.occurred_at_ms,
                json_extract(o.payload_json,'$.wave_activity.id'),json_extract(o.payload_json,'$.wave_activity.session_id'),
                json_extract(o.payload_json,'$.wave_activity.metadata_revision'),json_extract(o.payload_json,'$.wave_activity.end_reason')
            FROM local_mutation_outbox o
            WHERE o.event_type='LISTENING_EVENT_RECORDED' AND o.local_change_id>:after AND o.occurred_at_ms>=:since
              AND o.materialization_state=CASE WHEN :profile='legacy-unscoped' THEN 'UNMATERIALIZED' ELSE 'MATERIALIZED' END
              AND NOT EXISTS (SELECT 1 FROM retained r WHERE r.listening_event_id=o.local_change_id)
              AND NOT EXISTS (
                  SELECT 1 FROM portable_account_scope s JOIN portable_listening_alias a ON a.account_id=s.account_id
                  WHERE s.profile_id=:profile AND a.event_id=o.local_change_id
                    AND (o.materialized_event_id IS NULL OR EXISTS (
                        SELECT 1 FROM portable_listening_alias bound
                        WHERE bound.account_id=a.account_id AND bound.record_id=a.record_id
                            AND bound.event_id=o.materialized_event_id
                    ))
              )
        )
        SELECT e.listening_event_id AS eventId,o.materialized_event_id AS materializedEventId,
        coalesce(u.server_recording_id,u.server_user_track_ref_id,u.local_recording_id,u.local_user_track_ref_id) AS trackKey,
        u.raw_title AS title,u.raw_artist AS artist,m.payload_json AS metadata,
        e.started_at_ms AS startedAtMs,e.played_ms AS playedMs,e.track_duration_ms AS durationMs,
        e.excluded_from_taste AS excluded,e.event_origin AS origin,e.context AS context,e.created_at_ms AS updatedAtMs,
        e.wave_activity_id AS waveActivityId,e.wave_session_id AS waveSessionId,
        e.wave_metadata_revision AS waveMetadataRevision,e.wave_end_reason AS waveEndReason
        FROM sources e JOIN user_track_ref u ON u.local_user_track_ref_id=e.local_user_track_ref_id
        LEFT JOIN local_mutation_outbox o ON o.local_change_id=e.listening_event_id
        LEFT JOIN track_metadata_projection m ON m.local_user_track_ref_id=u.local_user_track_ref_id AND m.server_profile_id=u.server_profile_id
        WHERE e.server_profile_id=:profile AND u.server_profile_id=:profile AND e.created_at_ms>=:since AND e.listening_event_id>:after
        ORDER BY e.listening_event_id LIMIT :limit""")
    suspend fun localListeningPage(profile: String, since: Long, after: String, limit: Int): List<PortableLocalListeningRow>
    @Query("DELETE FROM portable_listening_pending WHERE server_profile_id=:profile AND listening_event_id IN (:ids)")
    suspend fun removeCapturedListens(profile: String, ids: List<String>)
    @Query("UPDATE portable_listening_pending SET server_profile_id=:profile WHERE server_profile_id='legacy-unscoped' AND listening_event_id=:id")
    suspend fun movePendingListen(id: String, profile: String)
    // A projected track's local ID is derived from its server reference. Sending it as
    // a new portable key would create another reference every time the preference is pulled.
    @Query("""SELECT p.local_user_track_ref_id AS id,
        coalesce(u.server_recording_id,u.server_user_track_ref_id,u.local_recording_id,u.local_user_track_ref_id) AS trackKey,
        u.raw_title AS title,u.raw_artist AS artist,p.preference,p.rating,p.excluded_from_taste AS excluded,
        p.updated_at_ms AS updatedAtMs,p.liked_at_ms AS likedAtMs
        FROM user_track_preference p JOIN user_track_ref u ON u.local_user_track_ref_id=p.local_user_track_ref_id
        WHERE p.server_profile_id=:profile AND u.server_profile_id=:profile AND p.updated_at_ms>=:since
        AND p.local_user_track_ref_id>:after ORDER BY p.local_user_track_ref_id LIMIT :limit""")
    suspend fun localPreferencePage(profile: String, since: Long, after: String, limit: Int): List<PortableLocalPreferenceRow>
    @Query("SELECT * FROM playlist WHERE server_profile_id=:profile AND created_at_ms>=:since AND local_playlist_id>:after ORDER BY local_playlist_id LIMIT :limit")
    suspend fun localPlaylistPage(profile: String, since: Long, after: String, limit: Int): List<PlaylistEntity>
    @Query("""SELECT e.local_playlist_entry_id AS id,coalesce(e.server_playlist_entry_id,e.local_playlist_entry_id) AS recordId,coalesce(p.server_playlist_id,p.local_playlist_id) AS playlistId,
        coalesce(u.server_recording_id,u.server_user_track_ref_id,u.local_recording_id,u.local_user_track_ref_id) AS trackKey,
        u.raw_title AS title,u.raw_artist AS artist,
        e.position_key AS positionKey,(e.removed_at_ms IS NOT NULL) AS deleted,coalesce(e.removed_at_ms,e.added_at_ms) AS updatedAtMs
        FROM playlist_entry e JOIN playlist p ON p.local_playlist_id=e.local_playlist_id
        JOIN user_track_ref u ON u.local_user_track_ref_id=e.local_user_track_ref_id
        WHERE e.server_profile_id=:profile AND p.server_profile_id=:profile AND u.server_profile_id=:profile
        AND p.created_at_ms>=:since AND e.added_at_ms>=:since AND e.local_playlist_entry_id>:after
        ORDER BY e.local_playlist_entry_id LIMIT :limit""")
    suspend fun localEntryPage(profile: String, since: Long, after: String, limit: Int): List<PortableLocalEntryRow>
}

object PortableAccountDataMigration : Migration(17, 18) {
    override suspend fun migrate(connection: SQLiteConnection) {
        listOf(
            "CREATE TABLE IF NOT EXISTS portable_account_scope (profile_id TEXT NOT NULL PRIMARY KEY,account_id TEXT NOT NULL,owner_since_ms INTEGER NOT NULL DEFAULT 0)",
            "CREATE INDEX IF NOT EXISTS index_portable_account_scope_account_id ON portable_account_scope(account_id)",
            "CREATE TABLE IF NOT EXISTS portable_account_record (account_id TEXT NOT NULL,record_id TEXT NOT NULL,kind TEXT NOT NULL,document_json TEXT NOT NULL,content_hash TEXT NOT NULL,revision INTEGER NOT NULL,PRIMARY KEY(account_id,record_id))",
            "CREATE INDEX IF NOT EXISTS index_portable_account_record_account_id_revision ON portable_account_record(account_id,revision)",
            "CREATE INDEX IF NOT EXISTS index_portable_account_record_account_id_kind_record_id ON portable_account_record(account_id,kind,record_id)",
            "CREATE TABLE IF NOT EXISTS portable_listening_alias (account_id TEXT NOT NULL,event_id TEXT NOT NULL,record_id TEXT NOT NULL,PRIMARY KEY(account_id,event_id),FOREIGN KEY(account_id,record_id) REFERENCES portable_account_record(account_id,record_id) ON UPDATE NO ACTION ON DELETE CASCADE)",
            "CREATE INDEX IF NOT EXISTS index_portable_listening_alias_account_id_record_id ON portable_listening_alias(account_id,record_id)",
            "CREATE TABLE IF NOT EXISTS portable_account_cursor (account_id TEXT NOT NULL,profile_id TEXT NOT NULL,source TEXT NOT NULL,cursor_time TEXT NOT NULL,cursor_id TEXT NOT NULL,uploaded_revision INTEGER NOT NULL,complete INTEGER NOT NULL,PRIMARY KEY(account_id,profile_id,source))",
            "CREATE TABLE IF NOT EXISTS portable_account_statistics (account_id TEXT NOT NULL,profile_id TEXT NOT NULL,document_json TEXT NOT NULL,through_ms INTEGER NOT NULL,PRIMARY KEY(account_id,profile_id))",
        ).forEach(connection::execSQL)
    }
}
