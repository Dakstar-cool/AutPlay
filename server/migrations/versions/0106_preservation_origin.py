"""Private metadata search results and consecutive acoustic observations."""

from alembic import op

revision = "0106_preservation_origin"
down_revision = "0105_preservation_archive"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE discovery.preservation_origin (
            owner uuid NOT NULL, event text NOT NULL, revision text NOT NULL,
            source text NOT NULL, attempted_at timestamptz NOT NULL,
            succeeded_at timestamptz, next_attempt timestamptz NOT NULL,
            error text, candidates jsonb NOT NULL,
            PRIMARY KEY(owner,event,revision,source),
            FOREIGN KEY(owner,event,revision) REFERENCES discovery.preservation_version
                ON DELETE CASCADE
        );
        CREATE TABLE discovery.preservation_print (
            owner uuid NOT NULL, source text NOT NULL, object_id text NOT NULL,
            algorithm text NOT NULL, sequence bigint NOT NULL, digest text NOT NULL,
            first_seen timestamptz NOT NULL, last_seen timestamptz NOT NULL,
            uploaded_at text, event text NOT NULL, revision text NOT NULL,
            PRIMARY KEY(owner,source,object_id,algorithm,sequence),
            FOREIGN KEY(owner,event,revision) REFERENCES discovery.preservation_version
                ON DELETE CASCADE
        );
    """)


def downgrade() -> None:
    op.execute("""
        DO $$ BEGIN
          IF EXISTS (SELECT FROM discovery.preservation_origin)
             OR EXISTS (SELECT FROM discovery.preservation_print) THEN
            RAISE EXCEPTION 'Refusing to erase origin or fingerprint history'
                USING ERRCODE='23514';
          END IF;
        END $$;
        DROP TABLE discovery.preservation_print, discovery.preservation_origin;
    """)
