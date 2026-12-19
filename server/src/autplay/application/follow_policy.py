"""Settings never grant rights. The provider must authorize each individual recording."""

from dataclasses import dataclass
from datetime import datetime, timedelta
from uuid import UUID

from sqlalchemy import delete
from sqlalchemy.dialects.postgresql import insert
from sqlalchemy.orm import Session

from autplay.adapters.postgresql.models.follow_policy import FollowAdditionRow, FollowPolicyRow

FOLLOW_PROVIDERS = ("YouTube",)
HISTORY_WINDOW = timedelta(days=7)


@dataclass(frozen=True, slots=True)
class FollowPolicy:
    enabled: bool = False
    include_guests: bool = False
    include_reissues: bool = False
    revision: int = 0
    provider: str = ""


def load_policy(session: Session, owner: UUID) -> FollowPolicy:
    row = session.get(FollowPolicyRow, owner, populate_existing=True)
    if row is None:
        return FollowPolicy()
    return FollowPolicy(
        enabled=row.enabled and row.provider in FOLLOW_PROVIDERS,
        include_guests=row.include_guests,
        include_reissues=row.include_reissues,
        revision=row.revision,
        provider=row.provider,
    )


def record_follow_addition(
    session: Session, *, user_id: UUID, request_id: UUID, track_id: UUID, added_at: datetime
) -> None:
    """Called in the same transaction as a new, authorized Vault publication."""
    row = FollowAdditionRow
    session.execute(
        delete(row).where(row.user_id == user_id, row.added_at < added_at - HISTORY_WINDOW)
    )
    session.execute(
        insert(row)
        .values(user_id=user_id, request_id=request_id, track_id=track_id, added_at=added_at)
        .on_conflict_do_nothing(index_elements=[row.request_id])
    )
