"""Persistent owner selection and a fenced, expiring host acknowledgement."""

from alembic import op

revision = "0092_dispatch_control"
down_revision = "0091_ingest_restore_cleanup"
branch_labels = depends_on = None


def upgrade() -> None:
    op.execute("""
        CREATE TABLE account.dispatch_control (
            singleton_id smallint PRIMARY KEY,
            selected text NOT NULL,
            serial bigint NOT NULL,
            snapshot jsonb NOT NULL,
            CONSTRAINT dispatch_control_singleton_check
                CHECK (singleton_id=1 AND selected IN ('B','C') AND serial>0)
        );
        REVOKE ALL ON account.dispatch_control FROM PUBLIC;
    """)


def downgrade() -> None:
    op.execute("""
        LOCK TABLE account.dispatch_control IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (SELECT FROM account.dispatch_control WHERE selected <> 'B'
                OR snapshot->>'applied' IS DISTINCT FROM 'B') THEN
                RAISE EXCEPTION 'Restore and verify static B before downgrade';
            END IF;
        END $$;
        DROP TABLE account.dispatch_control;
    """)
