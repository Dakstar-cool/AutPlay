package app.autplay.application.sync

import androidx.room3.useWriterConnection
import androidx.room3.withWriteTransaction

import app.autplay.data.local.AutPlayDatabase
import app.autplay.domain.LocalId
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class MusicResetStatus(val id: String?, val pending: Boolean)

internal class MusicResetRequiredException : IllegalStateException("ACCOUNT_MUSIC_RESET_REQUIRED")

// A portable pass may hold downloaded records while it waits on the network.
internal val musicDataResetBarrier = Mutex()

/** One authenticated account, including its proved portable scopes on this device. */
internal class MusicAccountReset(
    private val database: AutPlayDatabase,
    private val transport: OkHttpSyncTransport,
    private val stopPlayback: suspend () -> Unit,
) {
    suspend fun start(binding: ClientEventBinding, operation: String, expected: String?): ClientEventBinding =
        musicDataResetBarrier.withLock { apply(binding, transport.startMusicReset(binding, operation, expected)) }

    suspend fun recover(binding: ClientEventBinding): ClientEventBinding =
        musicDataResetBarrier.withLock { apply(binding, transport.musicResetStatus(binding)) }

    private suspend fun apply(binding: ClientEventBinding, status: MusicResetStatus): ClientEventBinding {
        if (!status.pending) return currentBinding(binding)
        val reset = requireNotNull(status.id)
        val epoch = LocalId(UUID.nameUUIDFromBytes("autplay-music-reset:$reset:${binding.deviceId.value}"
            .toByteArray(Charsets.UTF_8)).toString())
        val current = database.syncDao().cursor(binding.serverProfileId.value)
        if (current?.journalEpoch != epoch.value) {
            stopPlayback()
            database.withWriteTransaction {
                clearMusicData(binding)
                SyncBindingInitializer(database).ensure(binding.copy(journalEpoch = epoch))
            }
        }
        transport.acknowledgeMusicReset(binding, reset, epoch.value)
        return binding.copy(journalEpoch = epoch)
    }

    private suspend fun currentBinding(binding: ClientEventBinding): ClientEventBinding {
        val cursor = SyncBindingInitializer(database).ensure(binding.copy(journalEpoch = null))
        return binding.copy(journalEpoch = LocalId(cursor.journalEpoch))
    }

    private suspend fun clearMusicData(binding: ClientEventBinding) {
        val account = binding.userId.value
        val profile = binding.serverProfileId.value
        val scopes = database.portableAccountDao().scopes(account)
        val currentOwner = database.portableAccountDao().scope(profile)
        check(currentOwner == null || currentOwner.accountId == account) { "ACCOUNT_SCOPE_IDENTITY_CONFLICT" }
        val profiles = (scopes.map { it.profileId } + profile).distinct()
        check(profiles.size <= 32)
        database.waveAnswerQueueDao().clearOwner(account)
        database.useWriterConnection { tx ->
            suspend fun delete(sql: String, value: String) {
                tx.usePrepared(sql) { query ->
                    query.bindText(1, value)
                    query.step()
                }
            }
            tx.usePrepared("PRAGMA defer_foreign_keys = ON") { it.step() }
            delete("DELETE FROM local_mutation_outbox WHERE materialized_event_id IN " +
                "(SELECT event_id FROM offline_journal_event WHERE user_id=?)", account)
            if ("legacy-unscoped" in profiles) {
                tx.usePrepared("DELETE FROM local_mutation_outbox WHERE materialized_event_id IS NULL") { it.step() }
            }
            for (scope in profiles) {
                delete("DELETE FROM device_artist_exclusion WHERE profile_id=?", scope)
                for (table in profileTables) delete("DELETE FROM $table WHERE server_profile_id=?", scope)
                for (table in scopedTables) delete("DELETE FROM $table WHERE profile=?", scope)
                val rooms = "SELECT room_id FROM wave_room WHERE server_profile_id=?"
                delete("DELETE FROM wave_preflight WHERE room_id IN ($rooms)", scope)
                delete("DELETE FROM wave_queue_projection WHERE room_id IN ($rooms)", scope)
                delete("DELETE FROM wave_room WHERE server_profile_id=?", scope)
                val tracks = "SELECT local_user_track_ref_id FROM user_track_ref WHERE server_profile_id=?"
                delete("DELETE FROM track_search_content WHERE local_user_track_ref_id IN ($tracks)", scope)
                delete("DELETE FROM local_audio_state WHERE local_user_track_ref_id IN ($tracks)", scope)
                delete("DELETE FROM download_intent WHERE local_user_track_ref_id IN ($tracks)", scope)
                delete("DELETE FROM queue_entry WHERE local_user_track_ref_id IN ($tracks)", scope)
                delete("DELETE FROM match_candidate WHERE decision_id IN (SELECT decision_id FROM match_decision " +
                    "WHERE import_entry_id IN (SELECT import_entry_id FROM local_import_entry " +
                    "WHERE import_job_id IN (SELECT import_job_id FROM local_import_job WHERE server_profile_id=?)))", scope)
                delete("DELETE FROM match_decision WHERE import_entry_id IN (SELECT import_entry_id FROM local_import_entry " +
                    "WHERE import_job_id IN (SELECT import_job_id FROM local_import_job WHERE server_profile_id=?))", scope)
                delete("DELETE FROM local_import_entry WHERE import_job_id IN " +
                    "(SELECT import_job_id FROM local_import_job WHERE server_profile_id=?)", scope)
                delete("DELETE FROM local_import_job WHERE server_profile_id=?", scope)
                delete("DELETE FROM collection_preference_event WHERE owner=?", scope)
                delete("DELETE FROM user_track_ref WHERE server_profile_id=?", scope)
            }
            delete("DELETE FROM collection_preference_event WHERE owner=?", account)
            delete("DELETE FROM offline_journal_event WHERE user_id=?", account)
            delete("DELETE FROM journal_lineage WHERE user_id=?", account)
            for (table in portableTables) delete("DELETE FROM $table WHERE account_id=?", account)
        }
    }

    private companion object {

        val profileTables = listOf(
            "sync_cursor", "sync_runtime_status", "sync_bootstrap_state", "applied_server_event",
            "deferred_server_event", "aggregate_redirect", "tombstone", "sync_conflict",
            "recommendation_presentation", "recommendation_temporal_delta", "recommendation_pack",
            "recommendation_response_snapshot", "recommendation_interaction_fact",
            "wave_question_display", "wave_question",
            "remote_import_job_projection", "vault_upload_intent", "track_metadata_projection",
            "metadata_artwork_cache", "download_intent", "queue_snapshot", "listening_event",
            "listening_track_totals", "recommendation_listen", "moment_release_listen",
            "portable_listening_pending", "playlist_entry", "playlist",
            "user_track_preference", "library_entry",
        )
        val scopedTables = listOf("moment_entry", "moment_playlist", "catalog_page", "catalog_edition_track")
        val portableTables = listOf("portable_account_record", "portable_account_cursor", "portable_account_statistics")
    }
}
