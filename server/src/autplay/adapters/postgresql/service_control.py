"""Short owner authorizations and independent read-only checks from the host."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime, timedelta
from uuid import UUID

import psycopg
from sqlalchemy import func, select, text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import AuditEventRow, UserAccountRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow, WebTerminalReceiptRow
from autplay.application.service_control import Command, ControlError
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor

_FRESH = timedelta(minutes=10)


class ServiceAuthorizations:
    """Commit a short-lived request, never mark host work complete from the web tier."""

    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    def approve(self, actor: WebActor, command: Command) -> None:
        if actor.role is not AccountRole.OWNER:
            raise ControlError("forbidden")
        with self.sessions.begin() as s:
            s.execute(
                text("SELECT pg_advisory_xact_lock(hashtextextended('autplay.service.control',0))")
            )
            user = s.get(UserAccountRow, actor.user_id, with_for_update=True)
            web = s.get(WebSessionRow, actor.web_session_id, with_for_update=True)
            now = s.scalar(select(func.clock_timestamp()))
            if (
                not user
                or user.status != "ACTIVE"
                or user.deleted_at
                or user.role != "OWNER"
                or not web
                or web.revoked_at
                or web.user_id != actor.user_id
                or web.server_instance_id != actor.server_instance_id
                or web.token_generation != actor.token_generation
                or not isinstance(now, datetime)
                or now < web.issued_at
                or now >= min(web.absolute_expires_at, web.idle_expires_at, web.issued_at + _FRESH)
            ):
                raise ControlError("forbidden")
            event = "web.service_" + command.action
            prior = s.get(WebTerminalReceiptRow, command.operation)
            if prior is not None:
                if (
                    prior.server_instance_id != actor.server_instance_id
                    or prior.action != event
                    or prior.web_session_id != actor.web_session_id
                    or prior.token_generation != actor.token_generation
                    or prior.user_id != actor.user_id
                    or prior.request_sha256 != command.digest()
                ):
                    raise ControlError("changed")
                return
            s.add(
                WebTerminalReceiptRow(
                    operation_id=command.operation,
                    server_instance_id=actor.server_instance_id,
                    user_id=actor.user_id,
                    web_session_id=actor.web_session_id,
                    token_generation=actor.token_generation,
                    token_sha256=web.token_sha256,
                    action=event,
                    target_type="SERVICE",
                    target_id=actor.server_instance_id,
                    request_sha256=command.digest(),
                    outcome="APPLIED",
                    terminal_at=now,
                    receipt_expires_at=web.absolute_expires_at + timedelta(minutes=5),
                )
            )
            s.add(
                AuditEventRow(
                    occurred_at=now,
                    actor_type="ADMIN",
                    actor_user_id=actor.user_id,
                    action=event,
                    target_type="SERVICE",
                    target_id=actor.server_instance_id,
                    request_id=command.operation,
                    metadata_sanitized={"outcome": "AUTHORIZED"},
                )
            )


@dataclass(frozen=True, slots=True)
class Worker:
    process: UUID | None
    fresh: bool
    busy: bool
    jobs: int
    pending: bool


class HostChecks:
    """Connect using a dedicated libpq service restricted to the columns below."""

    def __init__(self, instance: UUID, *, dsn: str = "service=autplay-control") -> None:
        self.instance, self.dsn = instance, dsn

    def _connect(self) -> psycopg.Connection[tuple[object, ...]]:
        return psycopg.connect(
            self.dsn,
            connect_timeout=2,
            options="-c default_transaction_read_only=on -c statement_timeout=2500",
        )

    def check(self, command: Command) -> UUID:
        try:
            with self._connect() as conn:
                row = conn.execute(
                    """
                SELECT r.user_id FROM account.web_terminal_receipt r
                JOIN account.web_session w
                    USING (server_instance_id,user_id,web_session_id,token_generation)
                JOIN account.user_account u USING (user_id)
                WHERE r.server_instance_id=%s AND r.operation_id=%s AND r.request_sha256=%s
                  AND r.action=%s AND r.target_type='SERVICE' AND r.target_id=r.server_instance_id
                  AND r.outcome='APPLIED'
                  AND r.terminal_at BETWEEN now()-interval '30 seconds' AND now()
                  AND u.role='OWNER' AND u.status='ACTIVE' AND u.deleted_at IS NULL
                  AND w.issued_at>now()-interval '10 minutes' AND w.issued_at<=now()
                  AND w.revoked_at IS NULL
                  AND least(w.absolute_expires_at,w.idle_expires_at)>now()
                """,
                    (
                        self.instance,
                        command.operation,
                        command.digest(),
                        "web.service_" + command.action,
                    ),
                ).fetchone()
        except psycopg.Error:
            raise ControlError("database") from None
        if not row or not isinstance(row[0], UUID):
            raise ControlError("forbidden")
        return row[0]

    def active_owner(self, owner: UUID) -> bool:
        """A durable enrollment survives logout, never account suspension or demotion."""
        try:
            with self._connect() as conn:
                return (
                    conn.execute(
                        """
                    SELECT 1 FROM account.user_account u
                    WHERE u.user_id=%s AND u.role='OWNER' AND u.status='ACTIVE'
                      AND u.deleted_at IS NULL
                      AND EXISTS (SELECT FROM account.server_instance WHERE server_instance_id=%s)
                    """,
                        (owner, self.instance),
                    ).fetchone()
                    is not None
                )
        except psycopg.Error:
            raise ControlError("database") from None

    def worker(self) -> Worker:
        try:
            with self._connect() as conn:
                row = conn.execute(
                    """
                SELECT h.process_id,coalesce(h.running AND h.observed_at BETWEEN
                    now()-interval '30 seconds' AND now(),false),coalesce(h.busy,false),
                    (SELECT count(*) FROM jobs.job WHERE state='RUNNING'),
                    EXISTS(SELECT FROM jobs.job_attempt WHERE finished_at IS NULL)
                    OR EXISTS(SELECT FROM vault.ingest_execution WHERE closed_at IS NULL)
                    OR EXISTS(SELECT FROM vault.ingest_cleanup_execution WHERE closed_at IS NULL)
                    OR EXISTS(SELECT FROM vault.provider_maintenance WHERE closed_at IS NULL)
                    OR EXISTS(SELECT FROM account.resource_io_execution e
                        JOIN account.resource_admission a USING (operation_id)
                        WHERE e.closed_at IS NULL AND a.resource_type='DISCOVERY_ACQUISITION')
                FROM account.server_instance i
                LEFT JOIN jobs.worker_health h USING (server_instance_id)
                WHERE i.server_instance_id=%s
                """,
                    (self.instance,),
                ).fetchone()
        except psycopg.Error:
            raise ControlError("database") from None
        if not row or not isinstance(row[3], int):
            raise ControlError("database")
        return Worker(
            row[0] if isinstance(row[0], UUID) else None,
            bool(row[1]),
            bool(row[2]),
            row[3],
            bool(row[4]),
        )
