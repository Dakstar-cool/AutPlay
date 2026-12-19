"""Allow staging cleanup after a verified offline exit of the publishing process."""

from alembic import op
from sqlalchemy import text

revision = "0091_ingest_restore_cleanup"
down_revision = "0090_track_liked_at"
branch_labels = depends_on = None

_BEFORE = "w.closure_kind='PROCESS_EXIT'"
_AFTER = (
    "w.closure_kind IN ('PROCESS_EXIT','SUPERVISOR_EXIT')"
    " AND w.child_pid IS NOT NULL AND w.closed_at IS NOT NULL"
    " AND w.upload_session_id=c.claim_id"
)


def _change_guard(old: str, new: str) -> None:
    # Preserve the owner-purge exception installed by 0053, the trigger and its ACL.
    definition = op.get_bind().scalar(
        text(
            "SELECT pg_get_functiondef("
            "'app_private.protect_ingest_cleanup_execution()'::regprocedure)"
        )
    )
    if not isinstance(definition, str) or definition.count(old) != 1 or new in definition:
        raise RuntimeError("unexpected ingest cleanup execution guard")
    op.execute(definition.replace(old, new))


def upgrade() -> None:
    # Only authorize the start of cleanup. Its own successful exit is still mandatory.
    _change_guard(_BEFORE, _AFTER)


def downgrade() -> None:
    op.execute("""
        LOCK TABLE vault.ingest_execution, vault.ingest_cleanup_claim
            IN SHARE ROW EXCLUSIVE MODE;
        DO $$ BEGIN
            IF EXISTS (
                SELECT FROM vault.ingest_cleanup_claim c
                JOIN vault.ingest_execution w ON w.execution_id=c.work_execution_id
                WHERE c.completed_at IS NULL AND w.closure_kind='SUPERVISOR_EXIT'
            ) THEN
                RAISE EXCEPTION 'Finish restored ingest cleanup before downgrading';
            END IF;
        END $$;
    """)
    _change_guard(_AFTER, _BEFORE)
