"""Fence obsolete device music state without replacing account credentials."""

from alembic import op

revision = "0089_account_music_reset"
down_revision = "0088_online_playback"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        ALTER TABLE account.user_account ADD COLUMN music_reset_id uuid;
        ALTER TABLE account.device ADD COLUMN music_reset_id uuid;

        CREATE FUNCTION account.clear_music_account_data(owner uuid, operation uuid)
        RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path=pg_catalog AS $$
        DECLARE txn xid8 := pg_current_xact_id();
        BEGIN
            -- The application holds resource, sync-cursor and owner locks in this order.
            INSERT INTO app_private.privacy_purge_context VALUES(txn,owner,operation);

            DELETE FROM ml.offline_recommendation_pack WHERE user_id=owner;
            DELETE FROM library.user_interaction_event WHERE user_id=owner;
            DELETE FROM library.listening_event WHERE user_id=owner;
            DELETE FROM library.user_track_preference WHERE user_track_ref_id IN
                (SELECT user_track_ref_id FROM library.user_track_ref WHERE user_id=owner);
            DELETE FROM library.portable_taste_signal WHERE user_id=owner;
            DELETE FROM account.portable_record WHERE user_id=owner;
            DELETE FROM ml.recommendation_request WHERE user_id=owner;
            DELETE FROM ml.recommendation_temporal_snapshot WHERE user_id=owner;
            DELETE FROM ml.recommendation_input_snapshot WHERE user_id=owner;
            DELETE FROM ml.recommendation_adaptive_profile WHERE user_id=owner;
            DELETE FROM ml.recommendation_temporal_event WHERE user_id=owner;
            DELETE FROM ml.taste_cluster_member WHERE taste_cluster_id IN
                (SELECT taste_cluster_id FROM ml.taste_cluster WHERE user_id=owner);
            DELETE FROM ml.taste_cluster WHERE user_id=owner;

            DELETE FROM sync.tombstone WHERE user_id=owner;
            DELETE FROM sync.sync_event WHERE user_id=owner;
            DELETE FROM sync.device_event_inbox WHERE user_id=owner;
            DELETE FROM sync.bootstrap_snapshot_item WHERE snapshot_id IN
                (SELECT snapshot_id FROM sync.bootstrap_session WHERE user_id=owner);
            DELETE FROM sync.bootstrap_session WHERE user_id=owner;
            DELETE FROM sync.device_sync_cursor WHERE user_id=owner;
            DELETE FROM sync.idempotency_record WHERE scope LIKE 'sync-event:'||owner::text||':%';

            -- Retire private references. Catalogue recordings, editions and Vault bytes are shared.
            DELETE FROM library.library_entry WHERE user_id=owner;
            DELETE FROM playlist.playlist_entry WHERE playlist_id IN
                (SELECT playlist_id FROM playlist.playlist WHERE owner_user_id=owner);
            DELETE FROM playlist.smart_playlist_rule WHERE playlist_id IN
                (SELECT playlist_id FROM playlist.playlist WHERE owner_user_id=owner);
            UPDATE playlist.playlist
                SET deleted_at=clock_timestamp(),updated_at=clock_timestamp(),
                    row_version=row_version+1
                WHERE owner_user_id=owner AND deleted_at IS NULL;
            UPDATE library.user_track_ref
                SET deleted_at=clock_timestamp(),updated_at=clock_timestamp(),
                    row_version=row_version+1
                WHERE user_id=owner AND deleted_at IS NULL;
            DELETE FROM account.online_playback WHERE user_id=owner;

            UPDATE jobs.job SET cancel_requested_at=clock_timestamp()
                WHERE user_id=owner AND state NOT IN ('COMPLETED','FAILED','CANCELLED');
            UPDATE account.user_account SET music_reset_id=operation,onboarding_artists='{}'
                WHERE user_id=owner;
            DELETE FROM app_private.privacy_purge_context WHERE transaction_id=txn;
        END $$;
        REVOKE ALL ON FUNCTION account.clear_music_account_data(uuid, uuid) FROM PUBLIC;
    """)


def downgrade() -> None:
    op.execute("""
        DO $$ BEGIN
            IF EXISTS (SELECT FROM account.user_account WHERE music_reset_id IS NOT NULL) THEN
                RAISE EXCEPTION 'music account reset fences exist' USING ERRCODE='23514';
            END IF;
        END $$;
        DROP FUNCTION account.clear_music_account_data(uuid, uuid);
        ALTER TABLE account.device DROP COLUMN music_reset_id;
        ALTER TABLE account.user_account DROP COLUMN music_reset_id;
    """)
