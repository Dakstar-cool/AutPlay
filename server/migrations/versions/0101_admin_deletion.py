"""Allow owner-initiated deletion with a separate web receipt and the existing purge window."""

from alembic import op
from sqlalchemy import text

revision = "0101_admin_deletion"
down_revision = "0100_diagnostic_history"
branch_labels = depends_on = None

_DEVICE_CHECK = (
    "(contract_version='v1' AND platform IS NULL) OR "
    "COALESCE((contract_version='v2' AND platform IN ('ANDROID','MACOS')),false)"
)
_REQUEST_CHECK = f"""
  (({_DEVICE_CHECK}) AND admin_previous_status IS NULL
    AND actor_device_id IS NOT NULL AND actor_public_key_spki IS NOT NULL
    AND code_generation IS NOT NULL AND code_verifier_sha256 IS NOT NULL)
  OR (contract_version='admin-v1' AND platform IS NULL
    AND admin_previous_status IS NOT NULL
    AND admin_previous_status IN ('ACTIVE','SUSPENDED','DISABLED')
    AND actor_device_id IS NULL AND actor_public_key_spki IS NULL
    AND code_generation IS NULL AND code_verifier_sha256 IS NULL)
"""

# Keep the 0052 state machine, including the 0053 private purge exception, intact.
# An expired receipt must never prevent purge. Only the two web decisions require it.
_CANCEL = "IF NEW.state='CANCELLED' AND NOT EXISTS("
_ADMIN = """IF NEW.contract_version='admin-v1' THEN
   IF (TG_OP='INSERT' OR NEW.state='CANCELLED') AND NOT EXISTS(
     SELECT 1 FROM account.web_terminal_receipt r
     JOIN account.web_session s ON s.web_session_id=r.web_session_id
       AND s.user_id=r.user_id AND s.server_instance_id=r.server_instance_id
       AND s.token_generation=r.token_generation AND s.token_sha256=r.token_sha256
     JOIN account.user_account a ON a.user_id=r.user_id
     JOIN account.user_account target ON target.user_id=NEW.user_id
     WHERE r.server_instance_id=NEW.server_instance_id AND r.target_type='USER_ACCOUNT'
       AND r.target_id=NEW.user_id AND r.outcome='APPLIED' AND r.user_id<>NEW.user_id
       AND r.xmin=pg_current_xact_id()::xid AND r.receipt_expires_at>statement_timestamp()
       AND s.revoked_at IS NULL AND s.idle_expires_at>statement_timestamp()
       AND s.absolute_expires_at>statement_timestamp()
       AND a.role='OWNER' AND a.status='ACTIVE' AND a.deleted_at IS NULL
       AND target.role<>'OWNER' AND target.deleted_at IS NULL
       AND NOT EXISTS(SELECT 1 FROM account.user_account other
          WHERE other.role='OWNER' AND other.status='ACTIVE' AND other.deleted_at IS NULL
            AND other.user_id<>a.user_id)
       AND (
         (TG_OP='INSERT' AND r.action='web.managed_deletion_requested'
          AND r.operation_id=NEW.deletion_request_id AND r.terminal_at=NEW.requested_at
          AND r.request_sha256=NEW.request_sha256)
         OR (TG_OP='UPDATE' AND NEW.state='CANCELLED'
          AND r.action='web.managed_deletion_cancelled'
          AND r.operation_id=NEW.cancel_operation_id AND r.terminal_at=NEW.cancelled_at
          AND statement_timestamp()<NEW.cancel_before)
       )
   ) THEN
     RAISE EXCEPTION 'active owner deletion receipt is missing' USING ERRCODE='23514';
   END IF;
 ELSIF NEW.state='CANCELLED' AND NOT EXISTS("""

# The v2 function is shared with recovery and proof rows. Only the request table
# has a web variant, which never substitutes for the proof of a device request.
_DEVICE = "IF NEW.contract_version='v1' THEN RETURN NEW; END IF;"
_WEB = (
    """IF TG_TABLE_NAME='account_deletion_request' AND NEW.contract_version='admin-v1'
        THEN RETURN NEW; END IF;
      """
    + _DEVICE
)


def _patch_guard(name: str, original: str, changed: str, required: tuple[str, ...]) -> None:
    definition = op.get_bind().scalar(
        text("SELECT pg_get_functiondef(CAST(:name AS regprocedure))"), {"name": name + "()"}
    )
    if (
        not isinstance(definition, str)
        or definition.count(original) != 1
        or any(part not in definition for part in required)
    ):
        raise RuntimeError(f"Unexpected definition of {name}")
    op.execute(definition.replace(original, changed, 1))


def _guards(*, upgrade: bool) -> None:
    _patch_guard(
        "account.guard_deletion_request",
        _CANCEL if upgrade else _ADMIN,
        _ADMIN if upgrade else _CANCEL,
        (
            "app_private.privacy_owner_allowed(OLD.user_id)",
            "deletion transition is not monotonic",
            "deletion cancellation proof is missing",
        ),
    )
    _patch_guard(
        "app_private.check_deletion_v2",
        _DEVICE if upgrade else _WEB,
        _WEB if upgrade else _DEVICE,
        (
            "deletion request original mismatch",
            "deletion proof decision has no exact result",
            "deletion cancel original mismatch",
        ),
    )


def upgrade() -> None:
    op.execute(f"""
        ALTER TABLE account.account_deletion_request
          DROP CONSTRAINT deletion_request_v2_check,
          ADD COLUMN admin_previous_status text,
          ALTER COLUMN actor_device_id DROP NOT NULL,
          ALTER COLUMN actor_public_key_spki DROP NOT NULL,
          ALTER COLUMN code_generation DROP NOT NULL,
          ALTER COLUMN code_verifier_sha256 DROP NOT NULL,
          ADD CONSTRAINT deletion_request_v2_check CHECK ({_REQUEST_CHECK});
    """)
    _guards(upgrade=True)


def downgrade() -> None:
    op.execute("""
        LOCK TABLE account.account_deletion_request IN ACCESS EXCLUSIVE MODE;
        DO $$ BEGIN
          IF EXISTS (SELECT FROM account.account_deletion_request
                     WHERE contract_version='admin-v1') THEN
            RAISE EXCEPTION 'Refusing to discard retained admin deletion decisions';
          END IF;
        END $$;
    """)
    _guards(upgrade=False)
    op.execute(f"""
        ALTER TABLE account.account_deletion_request
          DROP CONSTRAINT deletion_request_v2_check,
          ALTER COLUMN actor_device_id SET NOT NULL,
          ALTER COLUMN actor_public_key_spki SET NOT NULL,
          ALTER COLUMN code_generation SET NOT NULL,
          ALTER COLUMN code_verifier_sha256 SET NOT NULL,
          DROP COLUMN admin_previous_status,
          ADD CONSTRAINT deletion_request_v2_check CHECK ({_DEVICE_CHECK});
    """)
