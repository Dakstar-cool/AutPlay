"""Queue per-device wakeups for newly created friend requests."""

from alembic import op

revision = "0087_friend_request_push"
down_revision = "0086_wave_code_join"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE social.friend_request_push_delivery (
            request_id uuid NOT NULL REFERENCES social.friend_request ON DELETE CASCADE,
            device_id uuid NOT NULL REFERENCES social.wave_push_subscription ON DELETE CASCADE,
            next_attempt_at timestamptz NOT NULL,
            attempts smallint NOT NULL DEFAULT 0,
            PRIMARY KEY (request_id, device_id)
        )
    """)
    op.execute("""
        CREATE INDEX ix_friend_request_push_ready
        ON social.friend_request_push_delivery (next_attempt_at)
    """)
    op.execute("""
        CREATE INDEX ix_friend_request_push_device
        ON social.friend_request_push_delivery (device_id)
    """)


def downgrade() -> None:
    op.drop_table("friend_request_push_delivery", schema="social")
