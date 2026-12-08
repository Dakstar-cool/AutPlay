"""Store the personal online playback lease and handoff checkpoint."""

from alembic import op

revision = "0088_online_playback"
down_revision = "0087_friend_request_push"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE account.online_playback (
            user_id uuid PRIMARY KEY REFERENCES account.user_account ON DELETE CASCADE,
            device_id uuid REFERENCES account.device ON DELETE SET NULL,
            lease_id uuid,
            expires_at timestamptz,
            requested_device_id uuid REFERENCES account.device ON DELETE SET NULL,
            request_expires_at timestamptz,
            checkpoint jsonb,
            CONSTRAINT ck_online_playback_lease CHECK (
                (lease_id IS NULL) = (expires_at IS NULL)
            )
        )
    """)


def downgrade() -> None:
    op.drop_table("online_playback", schema="account")
