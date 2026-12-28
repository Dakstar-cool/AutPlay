package app.autplay.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Query
import androidx.room3.Upsert
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import kotlinx.coroutines.flow.Flow

/**
 * A local rule (no musicBrainzKey) or a cached mapping to the account record.
 * Only the latter record crosses devices. Names and local keys stay here.
 */
@Entity(tableName = "device_artist_exclusion", primaryKeys = ["profile_id", "artist_id"])
data class DeviceArtistExclusion(
    @ColumnInfo(name = "profile_id") val profileId: String,
    @ColumnInfo(name = "artist_id") val artistId: String,
    @ColumnInfo(name = "account_id") val accountId: String?,
    @ColumnInfo(name = "musicbrainz_key") val musicBrainzKey: String?,
    val name: String,
    val counter: Long,
    val excluded: Boolean,
)

data class ArtistCreditEvidence(val trackId: String, val artistId: String, val name: String)

@Dao
interface ArtistExclusionDao {
    @Upsert suspend fun put(row: DeviceArtistExclusion)

    @Query("SELECT * FROM device_artist_exclusion WHERE profile_id=:profile ORDER BY artist_id")
    suspend fun rules(profile: String): List<DeviceArtistExclusion>

    @Query("""SELECT * FROM portable_account_record WHERE account_id=:account AND kind='ARTIST_EXCLUSION'
        ORDER BY record_id""")
    suspend fun portable(account: String): List<PortableAccountRecordEntity>

    @Query("""SELECT coalesce(max(r.revision),0) FROM portable_account_record r
        JOIN portable_account_scope s ON s.account_id=r.account_id
        WHERE s.profile_id=:profile AND r.kind='ARTIST_EXCLUSION'""")
    fun observeRevision(profile: String): Flow<Long>

    // Older pages and name-only matches use the same ranking key. Only an explicit JSON
    // boolean from the owner-scoped library lookup proves the cross-device identity.
    @Query("""SELECT a.server_artist_id AS id, a.name AS name,
          CASE WHEN json_valid(p.document) THEN
            CASE WHEN json_type(p.document,'$.artist_mbid_confirmed')='true'
              THEN json_extract(p.document,'$.artist_mbid') END
          END AS mbid
        FROM artist_projection a JOIN catalog_page p ON p.profile=a.server_profile_id
          AND p.pageKey='ranking-v2:' || :account || ':' || a.server_artist_id
        WHERE a.server_profile_id=:profile AND a.deleted_at_ms IS NULL AND coalesce(a.identity_status,'')!='PROVISIONAL'
        ORDER BY a.server_artist_id""")
    suspend fun resolved(profile: String, account: String): List<ResolvedExclusionArtist>

    @Query("""SELECT DISTINCT u.local_user_track_ref_id AS trackId, a.server_artist_id AS artistId, a.name AS name
        FROM user_track_ref u
        JOIN catalog_artist_credit_link l ON l.server_profile_id=u.server_profile_id
            AND l.subject_type='RECORDING' AND l.subject_server_id=u.server_recording_id
            AND l.deleted_at_ms IS NULL AND l.owner_scope_complete=1
        JOIN artist_credit_projection c ON c.server_profile_id=l.server_profile_id
            AND c.server_artist_credit_id=l.server_artist_credit_id AND c.deleted_at_ms IS NULL
        JOIN artist_credit_name_projection n ON n.server_profile_id=c.server_profile_id
            AND n.server_artist_credit_id=c.server_artist_credit_id
        JOIN artist_projection a ON a.server_profile_id=n.server_profile_id AND a.server_artist_id=n.server_artist_id
            AND a.deleted_at_ms IS NULL AND coalesce(a.identity_status,'')!='PROVISIONAL'
        WHERE u.server_profile_id=:profile AND u.deleted_at_ms IS NULL AND u.local_user_track_ref_id IN (:ids)
            AND EXISTS (SELECT 1 FROM catalog_artist_credit_link_owner o JOIN user_track_ref owned
                ON owned.server_profile_id=o.server_profile_id AND owned.server_recording_id=o.owner_recording_id
                WHERE o.server_profile_id=l.server_profile_id AND o.subject_type=l.subject_type
                    AND o.subject_server_id=l.subject_server_id AND o.owner_scope_id=l.owner_scope_id
                    AND owned.deleted_at_ms IS NULL)
        ORDER BY trackId, artistId""")
    suspend fun credits(profile: String, ids: List<String>): List<ArtistCreditEvidence>
}

data class ResolvedExclusionArtist(val id: String, val name: String, val mbid: String?)

/** F01 shipped to QA as schema 34. A parallel Voice QA also used 34, with different additions. */
internal object ArtistExclusionMigration : Migration(34, 35) {
    override suspend fun migrate(connection: SQLiteConnection) {
        val columns = connection.prepare("PRAGMA table_info(queue_entry)").use { statement ->
            buildSet { while (statement.step()) add(statement.getText(1)) }
        }
        check("moment" in columns || "automatic" in columns) { "Unknown queue schema at version 34" }
        // The Voice database already records the user's manual/automatic choices. Never infer them again.
        if ("moment" !in columns) MomentMigration.migrate(connection)
        if ("automatic" in columns) return
        connection.execSQL("""CREATE TABLE IF NOT EXISTS device_artist_exclusion (
            profile_id TEXT NOT NULL, artist_id TEXT NOT NULL, account_id TEXT, musicbrainz_key TEXT,
            name TEXT NOT NULL, counter INTEGER NOT NULL, excluded INTEGER NOT NULL,
            PRIMARY KEY(profile_id, artist_id))""")
        connection.execSQL("ALTER TABLE queue_entry ADD COLUMN automatic INTEGER NOT NULL DEFAULT 0")
        // Older manual and personal queues both use USER. Preserve every ambiguous position.
        connection.execSQL("""UPDATE queue_entry SET automatic=1
            WHERE moment IS NULL AND source_origin IN ('WAVE','RECOMMENDED') AND queue_snapshot_id IN
                (SELECT queue_snapshot_id FROM queue_snapshot WHERE queue_type='USER' AND source_context_id GLOB 'PERSONAL_WAVE_V1|*')""")
    }
}
