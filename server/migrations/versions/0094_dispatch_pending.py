"""Quarantine additional grants until a post-commit witness is available."""

from alembic import op

revision = "0094_dispatch_pending"
down_revision = "0093_dispatch_commit"
branch_labels = depends_on = None


def _static() -> None:
    op.execute("""
        LOCK TABLE account.dispatch_control IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (SELECT FROM account.dispatch_control WHERE selected <> 'B'
                OR snapshot->>'applied' IS DISTINCT FROM 'B') THEN
                RAISE EXCEPTION 'Restore and verify static B before changing dispatch confirmation';
            END IF;
        END $$;
    """)


def upgrade() -> None:
    _static()
    op.execute("""
        CREATE TABLE account.dispatch_pending (
            scope text NOT NULL,
            operation_id uuid NOT NULL,
            activation_id uuid NOT NULL,
            generation bigint NOT NULL,
            previous_activation_id uuid,
            waiting_until timestamptz,
            PRIMARY KEY (scope,operation_id),
            CONSTRAINT dispatch_pending_shape CHECK (
                (scope='TRANSFER' AND generation>0 AND
                    (previous_activation_id IS NULL)=(generation=1))
                OR (scope IN ('ingest_execution','ingest_cleanup_execution',
                    'provider_maintenance','metadata_execution','training_execution')
                    AND generation=0 AND previous_activation_id IS NULL
                    AND waiting_until IS NULL)
            )
        );
        REVOKE ALL ON account.dispatch_pending FROM PUBLIC;
    """)


def downgrade() -> None:
    _static()
    op.execute("""
        LOCK TABLE account.dispatch_pending IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (SELECT FROM account.dispatch_pending) THEN
                RAISE EXCEPTION 'Cannot remove unconfirmed dispatch grants';
            END IF;
        END $$;
        DROP TABLE account.dispatch_pending;
    """)
