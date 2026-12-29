package app.autplay.data.local

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Index
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import app.autplay.data.local.dao.WAVE_ALLOWED
import app.autplay.data.local.entity.UserTrackRefEntity

/** Private recovery state. No journal entry, portable record or dependency on a local track alias. */
@Entity(
    tableName = "wave_answer_queue",
    primaryKeys = [
        "server_profile_id", "owner_id", "sona_id", "binding_id", "device_id", "identity_epoch",
        "session_family_id", "server_recording_id", "theme",
    ],
    indices = [Index(value = ["owner_id"], name = "index_wave_answer_queue_owner_id")],
)
data class WaveAnswerQueueEntity(
    @ColumnInfo(name = "server_profile_id") val profileId: String,
    @ColumnInfo(name = "owner_id") val ownerId: String,
    @ColumnInfo(name = "sona_id") val sonaId: String,
    @ColumnInfo(name = "binding_id") val bindingId: String,
    @ColumnInfo(name = "device_id") val deviceId: String,
    @ColumnInfo(name = "identity_epoch") val identityEpoch: Long,
    @ColumnInfo(name = "session_family_id") val sessionFamilyId: String,
    @ColumnInfo(name = "server_recording_id") val serverRecordingId: String,
    val theme: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "session_generation") val sessionGeneration: Long,
    val snapshot: ByteArray,
) {
    override fun toString() = "WaveAnswerQueueEntity(<redacted>)"
}

private const val ANSWER_BINDING = """
    server_profile_id=:profileId AND owner_id=:ownerId AND sona_id=:sonaId
    AND binding_id=:bindingId AND device_id=:deviceId AND identity_epoch=:identityEpoch
    AND session_family_id=:sessionFamilyId
"""
private const val ANSWER_TARGET = ANSWER_BINDING + " AND server_recording_id=:serverRecordingId AND theme=:theme"

@Dao
abstract class WaveAnswerQueueDao {
    // A reference can outlive its library entry. Sync's initial AVAILABLE placeholder
    // does not yet identify one of the three playable states accepted by Sona.
    @Query(
        """SELECT u.* FROM user_track_ref u
           JOIN library_entry e ON e.local_user_track_ref_id = u.local_user_track_ref_id
               AND e.server_profile_id = u.server_profile_id
           WHERE u.server_profile_id=:profileId AND e.removed_at_ms IS NULL
           AND e.availability_status IN ('LOCAL', 'VAULT', 'EXTERNAL')
           AND u.server_recording_id=:serverRecordingId AND u.deleted_at_ms IS NULL AND """ +
            WAVE_ALLOWED + " ORDER BY u.local_user_track_ref_id",
    )
    abstract suspend fun tracks(profileId: String, serverRecordingId: String): List<UserTrackRefEntity>

    /** A local edit must not detach a queued answer while its credentials are temporarily unavailable. */
    @Query(
        """SELECT EXISTS(SELECT 1 FROM wave_answer_queue WHERE server_profile_id=:profileId
           AND server_recording_id=:recordingId AND theme=:theme)""",
    )
    abstract suspend fun containsTarget(profileId: String, recordingId: String, theme: String): Boolean

    /** Compare the returned session to the authenticated session before restoring a snapshot. */
    @Query("SELECT * FROM wave_answer_queue WHERE " + ANSWER_TARGET)
    abstract suspend fun find(
        profileId: String, ownerId: String, sonaId: String, bindingId: String, deviceId: String,
        identityEpoch: Long, sessionFamilyId: String, serverRecordingId: String, theme: String,
    ): WaveAnswerQueueEntity?

    @Query("SELECT * FROM wave_answer_queue WHERE " + ANSWER_BINDING + " ORDER BY server_recording_id, theme")
    abstract suspend fun listForBinding(
        profileId: String, ownerId: String, sonaId: String, bindingId: String, deviceId: String,
        identityEpoch: Long, sessionFamilyId: String,
    ): List<WaveAnswerQueueEntity>

    /** A concurrent insert returns -1. Never replace a pending event with a fresh empty state. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insert(row: WaveAnswerQueueEntity): Long

    /**
     * The caller verifies the live binding and the M5 successor. The single UPDATE also fences
     * replies to a superseded request, a prior session, and a row removed by account cleanup.
     */
    suspend fun replace(previous: WaveAnswerQueueEntity, next: WaveAnswerQueueEntity): Boolean {
        if (previous.copy(sessionId = next.sessionId, sessionGeneration = next.sessionGeneration,
                snapshot = next.snapshot) != next) return false
        val unchanged = next.sessionId == previous.sessionId &&
            next.sessionGeneration == previous.sessionGeneration
        val rotated = next.sessionId != previous.sessionId && previous.sessionGeneration != Long.MAX_VALUE &&
            next.sessionGeneration == previous.sessionGeneration + 1
        if (!unchanged && !rotated) return false
        return compareAndSet(
            previous.profileId, previous.ownerId, previous.sonaId, previous.bindingId, previous.deviceId,
            previous.identityEpoch, previous.sessionFamilyId, previous.serverRecordingId, previous.theme,
            previous.sessionId, previous.sessionGeneration, previous.snapshot,
            next.sessionId, next.sessionGeneration, next.snapshot,
        ) == 1
    }

    @Query(
        """UPDATE wave_answer_queue
           SET session_id=:sessionId, session_generation=:generation, snapshot=:snapshot
           WHERE """ + ANSWER_TARGET + """
           AND session_id=:oldSessionId AND session_generation=:oldGeneration AND snapshot=:oldSnapshot""",
    )
    protected abstract suspend fun compareAndSet(
        profileId: String, ownerId: String, sonaId: String, bindingId: String, deviceId: String,
        identityEpoch: Long, sessionFamilyId: String, serverRecordingId: String, theme: String,
        oldSessionId: String, oldGeneration: Long, oldSnapshot: ByteArray,
        sessionId: String, generation: Long, snapshot: ByteArray,
    ): Int

    @Query("DELETE FROM wave_answer_queue WHERE server_profile_id=:profileId")
    abstract suspend fun clearProfile(profileId: String): Int

    @Query("DELETE FROM wave_answer_queue WHERE owner_id=:ownerId")
    abstract suspend fun clearOwner(ownerId: String): Int
}

internal object WaveAnswerQueueMigration : Migration(31, 32) {
    override suspend fun migrate(connection: SQLiteConnection) {
        // Old local choices have no proof of a server binding or a confirmed revision.
        connection.execSQL("""CREATE TABLE wave_answer_queue (
            server_profile_id TEXT NOT NULL, owner_id TEXT NOT NULL, sona_id TEXT NOT NULL,
            binding_id TEXT NOT NULL, device_id TEXT NOT NULL, identity_epoch INTEGER NOT NULL,
            session_family_id TEXT NOT NULL, server_recording_id TEXT NOT NULL, theme TEXT NOT NULL,
            session_id TEXT NOT NULL, session_generation INTEGER NOT NULL, snapshot BLOB NOT NULL,
            PRIMARY KEY(server_profile_id, owner_id, sona_id, binding_id, device_id, identity_epoch,
                session_family_id, server_recording_id, theme)
        )""")
        connection.execSQL("CREATE INDEX index_wave_answer_queue_owner_id ON wave_answer_queue(owner_id)")
    }
}
