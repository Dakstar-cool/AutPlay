"""Private per-owner wave answers and idempotency receipts, independent of Sync v1."""

from alembic import op

revision = "0097_wave_answers"
down_revision = "0096_playlist_themes"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE wave.answer (
            user_id uuid NOT NULL REFERENCES account.user_account(user_id) ON DELETE CASCADE,
            recording_id uuid NOT NULL REFERENCES catalog.recording(recording_id) ON DELETE CASCADE,
            theme text NOT NULL CHECK (length(theme) BETWEEN 1 AND 128),
            revision bigint NOT NULL CHECK (revision > 0),
            event_id uuid NOT NULL,
            choice text,
            answered_at_ms bigint NOT NULL CHECK (answered_at_ms > 0),
            shown_at_ms bigint,
            algorithm_version text,
            position integer,
            PRIMARY KEY (user_id, recording_id, theme),
            CONSTRAINT answer_payload_check CHECK ((
                (choice IS NULL AND shown_at_ms IS NULL AND algorithm_version IS NULL
                    AND position IS NULL)
                OR (choice IN ('STRONG','PARTIAL','NO','UNSURE')
                    AND shown_at_ms BETWEEN 1 AND answered_at_ms
                    AND algorithm_version='playlist-indirect-v1' AND position BETWEEN 8 AND 10)
            ) IS TRUE)
        );
        CREATE TABLE wave.answer_receipt (
            user_id uuid NOT NULL REFERENCES account.user_account(user_id) ON DELETE CASCADE,
            event_id uuid NOT NULL,
            digest bytea NOT NULL CHECK (octet_length(digest)=32),
            PRIMARY KEY (user_id,event_id)
        );
        REVOKE ALL ON wave.answer, wave.answer_receipt FROM PUBLIC;

        -- The account reset procedure retires references without deleting the owner.
        CREATE FUNCTION app_private.reset_wave_answers() RETURNS trigger
        LANGUAGE plpgsql SET search_path=pg_catalog AS $$
        BEGIN
            DELETE FROM wave.answer WHERE user_id=NEW.user_id;
            DELETE FROM wave.answer_receipt WHERE user_id=NEW.user_id;
            RETURN NULL;
        END $$;
        REVOKE ALL ON FUNCTION app_private.reset_wave_answers() FROM PUBLIC;
        CREATE TRIGGER reset_wave_answers AFTER UPDATE OF music_reset_id ON account.user_account
            FOR EACH ROW WHEN (OLD.music_reset_id IS DISTINCT FROM NEW.music_reset_id)
            EXECUTE FUNCTION app_private.reset_wave_answers();
    """)


def downgrade() -> None:
    op.execute("""
        LOCK TABLE wave.answer, wave.answer_receipt IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (SELECT FROM wave.answer) OR EXISTS (SELECT FROM wave.answer_receipt) THEN
                RAISE EXCEPTION 'personal wave answers exist' USING ERRCODE='23514';
            END IF;
        END $$;
        DROP TRIGGER reset_wave_answers ON account.user_account;
        DROP FUNCTION app_private.reset_wave_answers();
        DROP TABLE wave.answer, wave.answer_receipt;
    """)
