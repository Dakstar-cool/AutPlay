package app.autplay.data.local

import androidx.room3.*
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.Flow

// Isolate these from both ordinary playlist exporters. A legacy reader must never see a
// playable whole-song row for an entry whose range it cannot represent.
@Entity(tableName = "moment_playlist", primaryKeys = ["profile", "id"])
data class MomentPlaylist(
    val profile: String,
    val id: String,
    val name: String,
    val mode: String,
    val restSeconds: Int,
    val updatedAt: Long,
    val deleted: Boolean = false,
    val dirty: Boolean = true,
    val createdAt: Long = updatedAt,
)

// Portable pages may deliver an entry before its parent or before the local library sync.
// Keep the original key, never bind by title, and resolve again as the library changes.
@Entity(tableName = "moment_entry", primaryKeys = ["profile", "id"], indices = [Index("profile", "playlistId")])
data class MomentEntry(
    val profile: String,
    val id: String,
    val playlistId: String,
    val trackKey: String,
    val title: String?,
    val version: String,
    val startMs: Long,
    val endMs: Long,
    val position: Long,
    val updatedAt: Long,
    val deleted: Boolean = false,
    val dirty: Boolean = true,
    val createdAt: Long = updatedAt,
)

data class MomentRow(@Embedded val entry: MomentEntry, val ref: String?)

data class MomentSummary(
    @Embedded val playlist: MomentPlaylist,
    val clipCount: Int,
    val durationMs: Long,
    val artworkRef: String?,
)

data class MomentDetail(@Embedded val row: MomentRow, val trackTitle: String?, val artist: String?)

// A local import may have a different recording key on a second device. Its stored digest
// finds a candidate only. Playback rechecks the bytes before it applies the stored range.
// Keep this selection identical in the playlist, queue and M03 projections.
internal const val MOMENT_TRACK_REF = """
    coalesce(
      (SELECT min(r.local_user_track_ref_id) FROM user_track_ref r
       WHERE r.server_profile_id=e.profile AND r.deleted_at_ms IS NULL AND e.trackKey IN
         (r.server_recording_id,r.server_user_track_ref_id,r.local_recording_id,r.local_user_track_ref_id)),
      CASE WHEN substr(e.version,1,7)='sha256:' THEN
        (SELECT min(a.local_user_track_ref_id) FROM local_audio_state a JOIN user_track_ref r
         ON r.local_user_track_ref_id=a.local_user_track_ref_id AND r.server_profile_id=e.profile
         WHERE r.deleted_at_ms IS NULL AND a.status='AVAILABLE'
           AND lower(hex(a.local_sha256))=substr(e.version,8))
      END)
"""

private const val MOMENT_ROWS = """
    SELECT e.*, $MOMENT_TRACK_REF AS ref
    FROM moment_entry e JOIN moment_playlist p ON p.profile=e.profile AND p.id=e.playlistId
    WHERE e.profile=:profile AND e.playlistId=:playlist AND NOT e.deleted AND NOT p.deleted ORDER BY e.position,e.id"""

@Dao
interface MomentDao {
    // Keep empty lists and unresolved entries. Rest is a playback policy, not audio.
    @Query("""
        SELECT p.*, count(m.id) AS clipCount, coalesce(sum(m.endMs - m.startMs), 0) AS durationMs,
            (SELECT $MOMENT_TRACK_REF FROM moment_entry e
             WHERE e.profile=p.profile AND e.playlistId=p.id AND NOT e.deleted
             ORDER BY e.position,e.id LIMIT 1) AS artworkRef
        FROM moment_playlist p LEFT JOIN moment_entry m
            ON m.profile=p.profile AND m.playlistId=p.id AND NOT m.deleted
        WHERE p.profile=:profile AND NOT p.deleted
        GROUP BY p.profile,p.id ORDER BY p.updatedAt DESC,p.id
    """)
    fun summaries(profile: String): Flow<List<MomentSummary>>

    // Deleted sources may still supply a label, never a playable reference.
    @Query("""
        SELECT m.*, coalesce(t.raw_title, CASE WHEN m.ref IS NULL AND m.title IS NULL THEN
            (SELECT r.raw_title FROM user_track_ref r
             WHERE r.server_profile_id=m.profile AND r.deleted_at_ms IS NOT NULL AND m.trackKey IN
                 (r.server_recording_id,r.server_user_track_ref_id,r.local_recording_id,r.local_user_track_ref_id)
             ORDER BY r.deleted_at_ms DESC,r.local_user_track_ref_id LIMIT 1)
            END) AS trackTitle, t.raw_artist AS artist FROM ($MOMENT_ROWS) m
        LEFT JOIN user_track_ref t ON t.local_user_track_ref_id=m.ref AND t.server_profile_id=m.profile
        ORDER BY m.position,m.id
    """)
    fun details(profile: String, playlist: String): Flow<List<MomentDetail>>

    @Query("SELECT * FROM moment_playlist WHERE profile=:profile AND NOT deleted ORDER BY updatedAt DESC,id")
    fun lists(profile: String): Flow<List<MomentPlaylist>>
    @Query("SELECT * FROM moment_playlist WHERE profile=:profile AND id=:id")
    fun observe(profile: String, id: String): Flow<MomentPlaylist?>
    @Query("SELECT * FROM moment_playlist WHERE profile=:profile AND id=:id")
    suspend fun playlist(profile: String, id: String): MomentPlaylist?
    @Query("SELECT * FROM moment_entry WHERE profile=:profile AND id=:id")
    suspend fun entry(profile: String, id: String): MomentEntry?
    @Query(MOMENT_ROWS)
    fun rows(profile: String, playlist: String): Flow<List<MomentRow>>
    @Query(MOMENT_ROWS)
    suspend fun snapshot(profile: String, playlist: String): List<MomentRow>
    @Upsert suspend fun put(row: MomentPlaylist)
    @Upsert suspend fun put(row: MomentEntry)
    @Query("""SELECT * FROM moment_playlist WHERE profile=:profile AND dirty
        AND createdAt>=:since ORDER BY id LIMIT 32""")
    suspend fun pendingLists(profile: String, since: Long): List<MomentPlaylist>
    @Query("""SELECT e.* FROM moment_entry e JOIN moment_playlist p
        ON p.profile=e.profile AND p.id=e.playlistId
        WHERE e.profile=:profile AND e.dirty AND e.createdAt>=:since AND p.createdAt>=:since
        ORDER BY e.id LIMIT 32""")
    suspend fun pendingEntries(profile: String, since: Long): List<MomentEntry>
    @Query("""SELECT * FROM portable_account_record WHERE account_id=:account AND revision>:after
        AND kind IN ('MOMENT_LIST','MOMENT_ENTRY') ORDER BY revision,record_id LIMIT 32""")
    suspend fun uploadPage(account: String, after: Long): List<PortableAccountRecordEntity>
}

internal object MomentMigration : Migration(33, 34) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("""CREATE TABLE moment_playlist (
            profile TEXT NOT NULL, id TEXT NOT NULL, name TEXT NOT NULL, mode TEXT NOT NULL,
            restSeconds INTEGER NOT NULL, updatedAt INTEGER NOT NULL, deleted INTEGER NOT NULL,
            dirty INTEGER NOT NULL, createdAt INTEGER NOT NULL, PRIMARY KEY(profile,id))""")
        connection.execSQL("""CREATE TABLE moment_entry (
            profile TEXT NOT NULL, id TEXT NOT NULL, playlistId TEXT NOT NULL, trackKey TEXT NOT NULL,
            title TEXT, version TEXT NOT NULL, startMs INTEGER NOT NULL, endMs INTEGER NOT NULL,
            position INTEGER NOT NULL, updatedAt INTEGER NOT NULL, deleted INTEGER NOT NULL,
            dirty INTEGER NOT NULL, createdAt INTEGER NOT NULL, PRIMARY KEY(profile,id))""")
        connection.execSQL("CREATE INDEX index_moment_entry_profile_playlistId ON moment_entry(profile,playlistId)")
        connection.execSQL("ALTER TABLE queue_entry ADD COLUMN moment TEXT")
        connection.execSQL("ALTER TABLE listening_event ADD COLUMN moment_range TEXT")
        connection.execSQL("ALTER TABLE listening_event ADD COLUMN moment_end TEXT")
    }
}
