"""Use the existing Vault maintenance slot for a leased integrity job."""

from alembic import op

revision = "0102_vault_integrity"
down_revision = "0101_admin_deletion"
branch_labels = depends_on = None


def _constraints(*, integrity: bool) -> str:
    # Keep the 0046 targets in both directions. An integrity execution may be
    # retried with a fresh execution ID while retaining the same job ID.
    action = ",'INTEGRITY'" if integrity else ""
    target = (
        """ OR (action='INTEGRITY' AND provider_execution_id IS NULL
    AND orphan_claim_id IS NULL AND upload_claim_id IS NULL
    AND storage_key IS NULL AND claim_id<>execution_id)"""
        if integrity
        else ""
    )
    return f"""
ALTER TABLE vault.provider_maintenance
  DROP CONSTRAINT provider_maintenance_target_check,
  DROP CONSTRAINT provider_maintenance_state_check,
  ADD CONSTRAINT provider_maintenance_target_check CHECK (
    (action IN ('CLEANUP','SCRATCH') AND provider_execution_id IS NOT NULL
    AND orphan_claim_id IS NULL AND upload_claim_id IS NULL AND storage_key IS NULL) OR
    (action IN ('ORPHAN_OBJECT','ORPHAN_MISSING') AND provider_execution_id IS NULL
    AND orphan_claim_id IS NOT NULL AND upload_claim_id IS NULL AND orphan_claim_id=claim_id
    AND storage_key IS NOT NULL) OR
    (action='INVENTORY' AND provider_execution_id IS NULL
    AND orphan_claim_id IS NULL AND upload_claim_id IS NULL AND storage_key IS NULL
    AND claim_id=execution_id) OR
    (action='UPLOAD_CLEANUP' AND provider_execution_id IS NULL
    AND orphan_claim_id IS NULL AND upload_claim_id IS NOT NULL
    AND upload_claim_id=claim_id AND storage_key IS NOT NULL){target}),
  ADD CONSTRAINT provider_maintenance_state_check CHECK (
    singleton_id=1 AND action IN
    ('CLEANUP','SCRATCH','ORPHAN_OBJECT','ORPHAN_MISSING','INVENTORY','UPLOAD_CLEANUP'{action})
    AND state IN ('PREPARED','RUNNING','CLOSED'));
"""


def upgrade() -> None:
    op.execute(_constraints(integrity=True))
    # The existing a_internal_io_admission trigger takes the shared budget
    # lock first. Check wall time after waiting on either authority row.
    op.execute("""
CREATE FUNCTION app_private.protect_vault_integrity_job() RETURNS trigger
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog AS $$
DECLARE deadline timestamptz;
BEGIN
  SELECT j.lease_deadline INTO deadline
  FROM jobs.job j JOIN account.user_account a ON a.user_id=j.user_id
  WHERE j.job_id=NEW.claim_id AND j.job_type='vault.integrity' AND j.schema_version=1
    AND j.state='RUNNING' AND j.cancel_requested_at IS NULL
    AND nullif(btrim(j.lease_owner),'') IS NOT NULL
    AND a.role='OWNER' AND a.status='ACTIVE' AND a.deleted_at IS NULL
  FOR SHARE OF a, j;
  IF NEW.state<>'PREPARED' OR deadline IS NULL OR deadline<=clock_timestamp() THEN
    RAISE EXCEPTION 'Vault integrity requires a live owner job lease' USING ERRCODE='23514';
  END IF;
  RETURN NEW;
END $$;
REVOKE ALL ON FUNCTION app_private.protect_vault_integrity_job() FROM PUBLIC;
CREATE TRIGGER vault_integrity_job_guard BEFORE INSERT ON vault.provider_maintenance
  FOR EACH ROW WHEN (NEW.action='INTEGRITY')
  EXECUTE FUNCTION app_private.protect_vault_integrity_job();
    """)


def downgrade() -> None:
    op.execute("""
LOCK TABLE vault.provider_maintenance IN ACCESS EXCLUSIVE MODE;
LOCK TABLE jobs.job IN SHARE MODE;
DO $$ BEGIN
  IF EXISTS (SELECT FROM vault.provider_maintenance WHERE action='INTEGRITY') THEN
    RAISE EXCEPTION 'Refusing to discard Vault integrity ownership';
  END IF;
  IF EXISTS (SELECT FROM jobs.job WHERE job_type='vault.integrity'
             AND state NOT IN ('COMPLETED','FAILED','CANCELLED')) THEN
    RAISE EXCEPTION 'Refusing to abandon unfinished Vault integrity jobs';
  END IF;
END $$;
DROP TRIGGER vault_integrity_job_guard ON vault.provider_maintenance;
DROP FUNCTION app_private.protect_vault_integrity_job();
    """)
    op.execute(_constraints(integrity=False))
