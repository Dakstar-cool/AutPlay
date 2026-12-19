"""Recheck a dynamic grant during PostgreSQL commit, before publication."""

from alembic import op

revision = "0093_dispatch_commit"
down_revision = "0092_dispatch_control"
branch_labels = None
depends_on = None

_INTERNAL = (
    "vault.ingest_execution",
    "vault.ingest_cleanup_execution",
    "vault.provider_maintenance",
    "library.metadata_execution",
    "ml.training_execution",
)


def upgrade() -> None:
    # The admission lock serializes the policy and the controller snapshot.
    # Losing a backend is independent of that lock. Inspect pg_locks again
    # inside COMMIT. Transaction-local context can only request a veto.
    op.execute("""
        CREATE FUNCTION app_private.verify_dispatch_commit() RETURNS trigger
        LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog AS $$
        DECLARE
            proof jsonb := current_setting('autplay.extra_grant', true)::jsonb;
        BEGIN
            IF NOT EXISTS (
                SELECT FROM account.dispatch_control d
                JOIN pg_locks l
                  ON l.pid = (d.snapshot->>'writer_pid')::integer
                 AND l.classid = (d.snapshot->>'writer_channel')::oid
                 AND l.database = (SELECT oid FROM pg_database WHERE datname=current_database())
                WHERE d.singleton_id=1 AND d.selected='C'
                  AND d.serial=(proof->>'serial')::bigint
                  AND d.snapshot->>'applied'='C' AND d.snapshot->>'requested'='C'
                  AND l.pid=(proof->>'pid')::integer AND l.classid=(proof->>'channel')::oid
                  AND l.locktype='advisory' AND l.granted AND l.mode='ExclusiveLock'
                  AND l.objsubid=2 AND l.objid>0::oid
                  AND extract(epoch FROM clock_timestamp()) < (proof->>'until')::double precision
            ) THEN
                RAISE EXCEPTION 'Dynamic grant lost its writer or expired' USING ERRCODE='AP008';
            END IF;
            RETURN NULL;
        END
        $$;
        REVOKE ALL ON FUNCTION app_private.verify_dispatch_commit() FROM PUBLIC;
    """)
    op.execute("""
        CREATE CONSTRAINT TRIGGER dispatch_extra_commit
        AFTER UPDATE ON account.resource_admission DEFERRABLE INITIALLY DEFERRED
        FOR EACH ROW WHEN (NEW.kind='TRANSFER' AND OLD.state='WAITING' AND NEW.state='ACTIVE'
            AND nullif(current_setting('autplay.extra_grant', true),'') IS NOT NULL)
        EXECUTE FUNCTION app_private.verify_dispatch_commit()
    """)
    for table in _INTERNAL:
        op.execute(f"""
            CREATE CONSTRAINT TRIGGER dispatch_extra_commit
            AFTER INSERT ON {table} DEFERRABLE INITIALLY DEFERRED
            FOR EACH ROW WHEN (NEW.state='PREPARED'
                AND nullif(current_setting('autplay.extra_grant', true),'') IS NOT NULL)
            EXECUTE FUNCTION app_private.verify_dispatch_commit()
        """)


def downgrade() -> None:
    op.execute("""
        LOCK TABLE account.dispatch_control IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (SELECT FROM account.dispatch_control WHERE selected <> 'B'
                OR snapshot->>'applied' IS DISTINCT FROM 'B') THEN
                RAISE EXCEPTION 'Restore and verify static B before removing the commit guard';
            END IF;
        END $$;
    """)
    for table in ("account.resource_admission", *_INTERNAL):
        op.execute(f"DROP TRIGGER dispatch_extra_commit ON {table}")
    op.execute("DROP FUNCTION app_private.verify_dispatch_commit()")
