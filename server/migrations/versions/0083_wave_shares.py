"""Persist recipient-bound personal Wave links and requests."""

from alembic import op

revision = "0083_wave_shares"
down_revision = "0082_wave_invitation_push"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE social.wave_share (
            share_id uuid PRIMARY KEY,
            owner_user_id uuid NOT NULL,
            recipient_user_id uuid NOT NULL,
            lower_user_id uuid GENERATED ALWAYS AS
                (least(owner_user_id, recipient_user_id)) STORED NOT NULL,
            higher_user_id uuid GENERATED ALWAYS AS
                (greatest(owner_user_id, recipient_user_id)) STORED NOT NULL,
            state text NOT NULL,
            created_at timestamptz NOT NULL,
            expires_at timestamptz NOT NULL,
            CONSTRAINT uq_wave_share_direction UNIQUE (owner_user_id, recipient_user_id),
            CONSTRAINT fk_wave_share_friendship FOREIGN KEY (lower_user_id, higher_user_id)
                REFERENCES social.friendship (lower_user_id, higher_user_id) ON DELETE CASCADE,
            CONSTRAINT ck_wave_share_state CHECK (state IN ('REQUESTED', 'ACTIVE')),
            CONSTRAINT ck_wave_share_expiry CHECK (expires_at > created_at)
        );
        CREATE INDEX ix_wave_share_friendship ON social.wave_share (lower_user_id, higher_user_id);
        CREATE INDEX ix_wave_share_recipient ON social.wave_share (recipient_user_id, expires_at);
        REVOKE ALL ON social.wave_share FROM PUBLIC;
    """)


def downgrade() -> None:
    op.execute("""DO $$ BEGIN
        IF EXISTS (SELECT FROM social.wave_share) THEN
            RAISE EXCEPTION 'personal Wave links or requests exist' USING ERRCODE = '23514';
        END IF;
    END $$""")
    op.drop_table("wave_share", schema="social")
