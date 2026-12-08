"""Allow reversible account suspension while preserving durable user data."""

from alembic import op

revision = "0084_account_suspension"
down_revision = "0083_wave_shares"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        ALTER TABLE account.user_account DROP CONSTRAINT ck_user_account_status;
        ALTER TABLE account.user_account ADD CONSTRAINT ck_user_account_status
            CHECK (status IN ('ACTIVE', 'DISABLED', 'DELETION_PENDING', 'SUSPENDED'));
        ALTER TABLE account.user_account ADD CONSTRAINT ck_user_account_suspension
            CHECK (status <> 'SUSPENDED' OR (deleted_at IS NULL AND role <> 'OWNER'));

        DROP TRIGGER trg_social_account_retire ON account.user_account;
        CREATE TRIGGER trg_social_account_retire BEFORE UPDATE ON account.user_account
            FOR EACH ROW WHEN (NEW.status <> 'SUSPENDED' OR NEW.deleted_at IS NOT NULL)
            EXECUTE FUNCTION social.retire_account_state();
        CREATE TRIGGER trg_social_account_delete BEFORE DELETE ON account.user_account
            FOR EACH ROW EXECUTE FUNCTION social.retire_account_state();

        DROP TRIGGER training_owner_unavailable ON account.user_account;
        CREATE TRIGGER training_owner_unavailable AFTER UPDATE ON account.user_account
            FOR EACH ROW WHEN (NEW.status <> 'SUSPENDED' OR NEW.deleted_at IS NOT NULL)
            EXECUTE FUNCTION account.training_owner_unavailable();

        DROP TRIGGER erase_sona_native_capture_account ON account.user_account;
        CREATE TRIGGER erase_sona_native_capture_account AFTER UPDATE ON account.user_account
            FOR EACH ROW WHEN (
                NEW.status NOT IN ('ACTIVE', 'SUSPENDED') OR NEW.deleted_at IS NOT NULL
            )
            EXECUTE FUNCTION ml.erase_sona_native_capture();

        DROP TRIGGER trg_social_retire_account_push ON account.user_account;
        CREATE TRIGGER trg_social_retire_account_push
            AFTER UPDATE OF status,deleted_at ON account.user_account
            FOR EACH ROW WHEN (NEW.status <> 'SUSPENDED' OR NEW.deleted_at IS NOT NULL)
            EXECUTE FUNCTION social.retire_wave_push_subscriptions();
    """)


def downgrade() -> None:
    op.execute("""
        DO $$ BEGIN
            IF EXISTS (SELECT FROM account.user_account WHERE status = 'SUSPENDED') THEN
                RAISE EXCEPTION 'suspended accounts exist' USING ERRCODE = '23514';
            END IF;
        END $$;

        DROP TRIGGER trg_social_account_retire ON account.user_account;
        DROP TRIGGER trg_social_account_delete ON account.user_account;
        CREATE TRIGGER trg_social_account_retire BEFORE UPDATE OR DELETE ON account.user_account
            FOR EACH ROW EXECUTE FUNCTION social.retire_account_state();

        DROP TRIGGER training_owner_unavailable ON account.user_account;
        CREATE TRIGGER training_owner_unavailable AFTER UPDATE ON account.user_account
            FOR EACH ROW EXECUTE FUNCTION account.training_owner_unavailable();

        DROP TRIGGER erase_sona_native_capture_account ON account.user_account;
        CREATE TRIGGER erase_sona_native_capture_account AFTER UPDATE ON account.user_account
            FOR EACH ROW WHEN (NEW.status <> 'ACTIVE' OR NEW.deleted_at IS NOT NULL)
            EXECUTE FUNCTION ml.erase_sona_native_capture();

        DROP TRIGGER trg_social_retire_account_push ON account.user_account;
        CREATE TRIGGER trg_social_retire_account_push
            AFTER UPDATE OF status,deleted_at ON account.user_account
            FOR EACH ROW EXECUTE FUNCTION social.retire_wave_push_subscriptions();

        ALTER TABLE account.user_account DROP CONSTRAINT ck_user_account_suspension;
        ALTER TABLE account.user_account DROP CONSTRAINT ck_user_account_status;
        ALTER TABLE account.user_account ADD CONSTRAINT ck_user_account_status
            CHECK (status IN ('ACTIVE', 'DISABLED', 'DELETION_PENDING'));
    """)
