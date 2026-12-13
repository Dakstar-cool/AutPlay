"""Keep the original time of a like separate from subsequent taste edits."""

from alembic import op

revision = "0090_track_liked_at"
down_revision = "0089_account_music_reset"
branch_labels = depends_on = None


def upgrade() -> None:
    # Old rows intentionally stay undated. updated_at also changes on unrelated edits.
    op.execute("""
        ALTER TABLE library.user_track_preference
        ADD COLUMN liked_at_ms bigint
        CONSTRAINT user_track_preference_check
        CHECK (liked_at_ms IS NULL OR
               (preference = 'LIKED' AND liked_at_ms BETWEEN 0 AND 8640000000000000))
    """)


def downgrade() -> None:
    # The old portable-account codec rejects unknown keys, even after the column is gone.
    op.execute("""
        LOCK TABLE account.portable_record IN SHARE ROW EXCLUSIVE MODE;
        LOCK TABLE library.user_track_preference IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (
                SELECT FROM library.user_track_preference WHERE liked_at_ms IS NOT NULL
            ) OR EXISTS (
                SELECT FROM account.portable_record
                WHERE kind = 'PREFERENCE' AND document ? 'liked_at_ms'
            ) THEN
                RAISE EXCEPTION 'track like dates exist' USING ERRCODE='23514';
            END IF;
            IF EXISTS (
                SELECT FROM account.portable_record
                WHERE kind = 'LISTENING' AND document ? 'wave_activity'
            ) THEN
                RAISE EXCEPTION 'portable wave activity exists' USING ERRCODE='23514';
            END IF;
        END $$;
        ALTER TABLE library.user_track_preference DROP COLUMN liked_at_ms;
    """)
