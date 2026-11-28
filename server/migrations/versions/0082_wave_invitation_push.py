"""Add optional, per-device UnifiedPush delivery for Wave invitations."""

from alembic import op

revision = "0082_wave_invitation_push"
down_revision = "0081_artist_onboarding"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE social.wave_push_subscription (
            device_id uuid PRIMARY KEY,
            user_id uuid NOT NULL,
            topic text NOT NULL UNIQUE,
            public_key bytea NOT NULL CHECK (octet_length(public_key) = 65),
            auth_secret bytea NOT NULL CHECK (octet_length(auth_secret) = 16),
            FOREIGN KEY (user_id, device_id) REFERENCES account.device(user_id, device_id)
                ON DELETE CASCADE
        )
    """)
    op.execute(
        "CREATE INDEX wave_push_subscription_user_idx ON social.wave_push_subscription (user_id)"
    )
    op.execute("""
        CREATE TABLE social.wave_push_delivery (
            invitation_id uuid NOT NULL REFERENCES social.friend_room_invitation ON DELETE CASCADE,
            device_id uuid NOT NULL REFERENCES social.wave_push_subscription ON DELETE CASCADE,
            next_attempt_at timestamptz NOT NULL,
            attempts smallint NOT NULL DEFAULT 0,
            PRIMARY KEY (invitation_id, device_id)
        )
    """)
    op.execute(
        "CREATE INDEX wave_push_delivery_ready_idx ON social.wave_push_delivery (next_attempt_at)"
    )
    op.execute(
        "CREATE INDEX wave_push_delivery_device_idx ON social.wave_push_delivery (device_id)"
    )
    op.execute("""
        CREATE FUNCTION social.retire_wave_push_subscriptions() RETURNS trigger
        LANGUAGE plpgsql AS $$
        BEGIN
          IF TG_TABLE_NAME = 'device' THEN
            IF NEW.revoked_at IS NOT NULL THEN
              DELETE FROM social.wave_push_subscription WHERE device_id=NEW.device_id;
            END IF;
          ELSIF NEW.status <> 'ACTIVE' OR NEW.deleted_at IS NOT NULL THEN
            DELETE FROM social.wave_push_subscription WHERE user_id=NEW.user_id;
          END IF;
          RETURN NEW;
        END $$;
        CREATE TRIGGER trg_social_retire_device_push
            AFTER UPDATE OF revoked_at ON account.device
            FOR EACH ROW EXECUTE FUNCTION social.retire_wave_push_subscriptions();
        CREATE TRIGGER trg_social_retire_account_push
            AFTER UPDATE OF status,deleted_at ON account.user_account
            FOR EACH ROW EXECUTE FUNCTION social.retire_wave_push_subscriptions();
    """)


def downgrade() -> None:
    op.execute("""
        DO $$ BEGIN
          IF EXISTS (SELECT FROM social.wave_push_subscription) THEN
            RAISE EXCEPTION 'Wave push subscriptions exist' USING ERRCODE='23514';
          END IF;
        END $$;
    """)
    op.execute("DROP TRIGGER trg_social_retire_device_push ON account.device")
    op.execute("DROP TRIGGER trg_social_retire_account_push ON account.user_account")
    op.execute("DROP FUNCTION social.retire_wave_push_subscriptions()")
    op.drop_table("wave_push_delivery", schema="social")
    op.drop_table("wave_push_subscription", schema="social")
