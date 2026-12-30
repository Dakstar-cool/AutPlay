"""Short-lived read fences for callers that never mutate account authority."""

from uuid import UUID

from sqlalchemy import text
from sqlalchemy.orm import Session


def lock_active_session_generation(
    session: Session, user_id: UUID, device_id: UUID, session_id: UUID
) -> int | None:
    """Keep revocation and generation changes out until this transaction ends.

    The dependent CTEs lock in the same order as refresh and logout. SHARE
    allows other readers and sync FK checks, while still excluding non-key
    updates such as revoked_at. Sample the database clock after the last wait.
    """
    return _active_session_generation(session, user_id, device_id, session_id, lock=True)


def snapshot_active_session_generation(
    session: Session, user_id: UUID, device_id: UUID, session_id: UUID
) -> int | None:
    """Precheck a read snapshot. Recheck under SHARE before returning any data."""
    return _active_session_generation(session, user_id, device_id, session_id, lock=False)


def _active_session_generation(
    session: Session, user_id: UUID, device_id: UUID, session_id: UUID, *, lock: bool
) -> int | None:
    generation: int | None = session.scalar(
        text(f"""
            WITH owner AS (
                SELECT user_id, authority_generation FROM account.user_account
                WHERE user_id = :user_id AND status = 'ACTIVE' AND deleted_at IS NULL
                {"FOR SHARE" if lock else ""}
            ), device AS (
                SELECT d.user_id, d.device_id, o.authority_generation
                FROM owner o JOIN account.device d USING (user_id)
                WHERE d.device_id = :device_id AND d.revoked_at IS NULL
                {"FOR SHARE OF d" if lock else ""}
            ), credential AS (
                SELECT d.authority_generation, s.expires_at
                FROM device d JOIN account.user_session s USING (user_id, device_id)
                WHERE s.session_id = :session_id AND s.revoked_at IS NULL
                {"FOR SHARE OF s" if lock else ""}
            )
            SELECT authority_generation FROM credential WHERE expires_at > clock_timestamp()
        """),
        {"user_id": user_id, "device_id": device_id, "session_id": session_id},
    )
    return generation
