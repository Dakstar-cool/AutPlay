"""Owner-scoped immutable file identities and reviewer decisions."""

from alembic import op

revision = "0105_preservation_archive"
down_revision = "0104_preservation_monitor"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
    CREATE TABLE discovery.preservation_runtime (
        owner uuid PRIMARY KEY REFERENCES account.user_account(user_id) ON DELETE CASCADE,
        mode text NOT NULL DEFAULT 'report',
        worker_at timestamptz,
        registry text NOT NULL DEFAULT 'missing',
        stamp text,
        checked_at timestamptz
    );
    CREATE TABLE discovery.preservation_version (
        owner uuid NOT NULL, event text NOT NULL, revision text NOT NULL,
        document jsonb NOT NULL,
        digest text, object_id uuid REFERENCES vault.vault_object(vault_object_id),
        variant_id uuid REFERENCES vault.audio_variant(audio_variant_id),
        job_id uuid, reason text,
        decision text, basis text,
        verified_at timestamptz, restored_at timestamptz,
        corrupt boolean NOT NULL DEFAULT false,
        removed_at timestamptz,
        seen_at timestamptz NOT NULL DEFAULT now(),
        PRIMARY KEY(owner,event,revision),
        FOREIGN KEY(owner,event) REFERENCES discovery.preservation_case ON DELETE CASCADE
    );
    CREATE INDEX preservation_by_digest ON discovery.preservation_version(owner,digest);
    CREATE INDEX preservation_by_variant ON discovery.preservation_version(variant_id);
    CREATE TABLE discovery.preservation_decision (
        id uuid PRIMARY KEY DEFAULT uuidv7(),
        owner uuid NOT NULL, event text NOT NULL, revision text NOT NULL,
        decision text NOT NULL, basis text NOT NULL,
        decided_at timestamptz NOT NULL DEFAULT now(),
        FOREIGN KEY(owner,event,revision) REFERENCES discovery.preservation_version
            ON DELETE CASCADE
    );
    """)


def downgrade() -> None:
    op.execute("""
    DO $$ BEGIN
      IF EXISTS(SELECT FROM discovery.preservation_version)
        OR EXISTS(SELECT FROM discovery.preservation_runtime) THEN
          RAISE EXCEPTION 'Archive in use. Pause it without dropping retained evidence.'
            USING ERRCODE='23514';
      END IF;
    END $$;
    DROP TABLE discovery.preservation_decision, discovery.preservation_version,
               discovery.preservation_runtime;
    """)
