"""Subscription controls for the administrator's own library."""

from dataclasses import dataclass
from datetime import datetime, timedelta
from uuid import UUID

from sqlalchemy import exists, literal, select, tuple_
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import (
    AuditEventRow,
    FollowAdditionRow,
    FollowPolicyRow,
    InternetAcquisitionRow,
    JobRow,
    LibraryEntryRow,
    UserTrackRefRow,
    WebTerminalReceiptRow,
)
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.adapters.postgresql.web_admin import SqlAlchemyWebAdminRepository
from autplay.application.acquisition_progress import cancel_consumers
from autplay.application.follow_policy import (
    FOLLOW_PROVIDERS,
    HISTORY_WINDOW,
    FollowPolicy,
    load_policy,
)
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.domain.web_admin import WebActor, WebAdminError

_PAGE_SIZE = 50
_ACTION = "web.follow_policy_changed"


@dataclass(frozen=True, slots=True)
class Addition:
    title: str
    artist: str
    provider: str
    added_at: datetime


@dataclass(frozen=True, slots=True)
class FollowPage:
    policy: FollowPolicy
    additions: tuple[Addition, ...]
    before: UUID | None
    configured: bool
    providers: tuple[str, ...] = FOLLOW_PROVIDERS


def _withdraw(session: Session, owner: UUID) -> None:
    # Search only unfinished provider work and Vault handoffs. A large library may have
    # many more subscriptions than active jobs. Manual and catalogue requests survive.
    job, source = JobRow, InternetAcquisitionRow
    statements = session.scalars(
        select(job.checkpoint["catalogue_consumers"])
        .join(source, source.job_id == job.job_id)
        .where(
            job.user_id == owner,
            source.user_id == owner,
            job.job_type == "music.internet.acquire",
            source.state.not_in(("READY", "FAILED")),
            job.checkpoint.has_key("follow_until"),
        )
    )
    consumers = {
        key
        for items in statements
        if isinstance(items, list)
        for key in items
        if isinstance(key, str) and key.startswith("follow:")
    }
    for key in sorted(consumers):
        cancel_consumers(session, owner, key, set())


class FollowAdmin:
    def __init__(self, sessions: sessionmaker[Session], *, configured: bool) -> None:
        self.sessions = sessions
        self.configured = configured

    def page(self, actor: WebActor, before: UUID | None = None) -> FollowPage:
        with self.sessions.begin() as session:
            _, now = SqlAlchemyWebAdminRepository(session).require_current_admin_session(
                actor, mutation=False
            )
            owner = actor.user_id
            add, source, ref, entry = (
                FollowAdditionRow,
                InternetAcquisitionRow,
                UserTrackRefRow,
                LibraryEntryRow,
            )
            query = (
                select(
                    add.request_id,
                    add.added_at,
                    source.selected_snapshot["title"].astext,
                    source.selected_snapshot["artist"].astext,
                    source.selected_snapshot["provider"].astext,
                )
                .join(source, source.acquisition_id == add.request_id)
                .join(ref, ref.user_track_ref_id == add.track_id)
                .where(
                    add.user_id == owner,
                    add.added_at >= now - HISTORY_WINDOW,
                    add.added_at <= now,
                    source.user_id == owner,
                    source.user_track_ref_id == add.track_id,
                    source.state == "READY",
                    source.selected_snapshot["provider"].astext.in_(FOLLOW_PROVIDERS),
                    ref.user_id == owner,
                    ref.deleted_at.is_(None),
                    exists(
                        select(entry.library_entry_id).where(
                            entry.user_id == owner,
                            entry.user_track_ref_id == add.track_id,
                            entry.removed_at.is_(None),
                        )
                    ),
                )
            )
            if before is not None:
                marker = session.scalar(
                    select(add.added_at).where(
                        add.user_id == owner,
                        add.request_id == before,
                        add.added_at.between(now - HISTORY_WINDOW, now),
                    )
                )
                if marker is None:
                    raise WebAdminError("follow_page_expired")
                query = query.where(
                    tuple_(add.added_at, add.request_id) < tuple_(literal(marker), literal(before))
                )
            rows = session.execute(
                query.order_by(add.added_at.desc(), add.request_id.desc()).limit(_PAGE_SIZE + 1)
            ).all()
            return FollowPage(
                policy=load_policy(session, owner),
                additions=tuple(
                    Addition((title or "—")[:200], (artist or "—")[:200], provider, at)
                    for _, at, title, artist, provider in rows[:_PAGE_SIZE]
                ),
                before=rows[_PAGE_SIZE - 1][0] if len(rows) > _PAGE_SIZE else None,
                configured=self.configured,
            )

    def save(
        self, actor: WebActor, operation: UUID, request_hash: bytes, update: FollowPolicy
    ) -> None:
        if update.provider not in FOLLOW_PROVIDERS or update.revision < 0:
            raise WebAdminError("follow_invalid")
        with self.sessions.begin() as session:
            owner = actor.user_id
            lock_resource_admission(session)
            _acquire_sync_owner_publish_lock(session, owner)
            web, now = SqlAlchemyWebAdminRepository(session).require_current_admin_session(
                actor, mutation=True
            )
            receipt = session.get(WebTerminalReceiptRow, operation)
            if receipt is not None:
                if (
                    receipt.server_instance_id != actor.server_instance_id
                    or receipt.web_session_id != actor.web_session_id
                    or receipt.token_generation != actor.token_generation
                    or receipt.user_id != owner
                    or receipt.action != _ACTION
                    or receipt.request_sha256 != request_hash
                    or receipt.receipt_expires_at <= now
                ):
                    raise WebAdminError("follow_conflict")
                return

            previous = load_policy(session, owner)
            if update.revision != previous.revision:
                raise WebAdminError("follow_conflict")
            if previous.enabled and (
                not update.enabled
                or previous.provider != update.provider
                or (previous.include_guests and not update.include_guests)
                or (previous.include_reissues and not update.include_reissues)
            ):
                _withdraw(session, owner)
            row = session.get(FollowPolicyRow, owner)
            if row is None:
                row = FollowPolicyRow(user_id=owner)
                session.add(row)
            row.enabled = update.enabled
            row.provider = update.provider
            row.include_guests = update.include_guests
            row.include_reissues = update.include_reissues
            row.revision = previous.revision + 1
            session.add(
                WebTerminalReceiptRow(
                    operation_id=operation,
                    server_instance_id=actor.server_instance_id,
                    user_id=owner,
                    web_session_id=actor.web_session_id,
                    token_generation=actor.token_generation,
                    token_sha256=web.token_sha256,
                    action=_ACTION,
                    target_type="USER_ACCOUNT",
                    target_id=owner,
                    request_sha256=request_hash,
                    outcome="APPLIED",
                    terminal_at=now,
                    receipt_expires_at=now + timedelta(hours=24),
                )
            )
            session.add(
                AuditEventRow(
                    actor_type="ADMIN",
                    actor_user_id=owner,
                    action=_ACTION,
                    target_type="USER_ACCOUNT",
                    target_id=owner,
                    request_id=operation,
                    occurred_at=now,
                    metadata_sanitized={"revision": row.revision, "enabled": row.enabled},
                )
            )
