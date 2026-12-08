"""Serialize personal playback ownership by account and fence old devices."""

from __future__ import annotations

import json
from datetime import datetime, timedelta
from enum import StrEnum
from typing import Any
from uuid import UUID, uuid4

from sqlalchemy import text
from sqlalchemy.orm import Session, sessionmaker

from autplay.domain.auth import Principal

LEASE_SECONDS = 12
TRANSFER_SECONDS = 25


class OnlinePlaybackAction(StrEnum):
    ACQUIRE = "acquire"
    CHECKPOINT = "checkpoint"
    RELEASE = "release"
    TRANSFER = "transfer"


class OnlinePlaybackService:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self._sessions = sessions

    def status(self, actor: Principal) -> dict[str, object]:
        with self._sessions() as session:
            row = self._read(session, actor.user_id)
            if row is None:
                return {"state": "idle"}
            now = session.execute(text("SELECT clock_timestamp()")).scalar_one()
            active = self._active(row, now)
            if active and row.device_id != actor.device_id:
                return {"state": "busy", "device_name": row.device_name}
            return {"state": "local" if active else "idle"}

    def change(
        self,
        actor: Principal,
        action: OnlinePlaybackAction,
        lease_id: UUID | None,
        checkpoint: dict[str, Any] | None,
    ) -> dict[str, object]:
        with self._sessions.begin() as session:
            session.execute(
                text(
                    "INSERT INTO account.online_playback (user_id) VALUES (:user) "
                    "ON CONFLICT DO NOTHING"
                ),
                {"user": actor.user_id},
            )
            row = self._read(session, actor.user_id, lock=True)
            assert row is not None
            # Read the clock after acquiring the account's lease lock.
            now = session.execute(text("SELECT clock_timestamp()")).scalar_one()
            active = self._active(row, now)
            owns = active and row.device_id == actor.device_id
            pending = (
                row.requested_device_id
                if row.request_expires_at is not None and row.request_expires_at > now
                else None
            )
            args = {
                "user": actor.user_id,
                "device": actor.device_id,
                "checkpoint": json.dumps(checkpoint),
            }
            if action in (OnlinePlaybackAction.CHECKPOINT, OnlinePlaybackAction.RELEASE):
                if not owns or lease_id != row.lease_id:
                    return {"state": "lost"}
                if action == OnlinePlaybackAction.RELEASE:
                    session.execute(
                        text("""
                        UPDATE account.online_playback SET
                            device_id=NULL, lease_id=NULL, expires_at=NULL,
                            checkpoint=COALESCE(
                                NULLIF(CAST(:checkpoint AS jsonb), 'null'::jsonb), checkpoint
                            )
                        WHERE user_id=:user
                    """),
                        args,
                    )
                    return {"state": "idle"}
                if pending is not None and pending != actor.device_id:
                    return {"state": "yield"}
                return self._renew(session, args, row.lease_id, now, keep_checkpoint=True)
            if pending is not None and pending != actor.device_id:
                return {"state": "busy", "device_name": row.device_name}
            if action == OnlinePlaybackAction.ACQUIRE:
                if active and not owns:
                    return {"state": "busy", "device_name": row.device_name}
                if pending is not None and not owns:
                    return {"state": "pending", "device_name": row.device_name}
                return self._renew(
                    session, args, row.lease_id if owns else uuid4(), now, keep_checkpoint=owns
                )
            if active and not owns:
                if pending is None:
                    session.execute(
                        text("""
                        UPDATE account.online_playback
                        SET requested_device_id=:device, request_expires_at=:until
                        WHERE user_id=:user
                    """),
                        {**args, "until": now + timedelta(seconds=TRANSFER_SECONDS)},
                    )
                return {"state": "pending", "device_name": row.device_name}
            if row.checkpoint is None:
                return {"state": "empty"}
            # An interrupted response can be replayed by the newly granted device.
            return {
                **self._renew(
                    session, args, row.lease_id if owns else uuid4(), now, keep_checkpoint=True
                ),
                "checkpoint": row.checkpoint,
            }

    @staticmethod
    def _active(row: Any, now: datetime) -> bool:
        return bool(
            row.device_id and row.revoked_at is None and row.expires_at and row.expires_at > now
        )

    @staticmethod
    def _read(session: Session, user_id: UUID, *, lock: bool = False) -> Any:
        lock_clause = "FOR UPDATE OF p" if lock else ""
        return (
            session.execute(
                text(f"""
            SELECT p.*, d.device_name, d.revoked_at
            FROM account.online_playback p LEFT JOIN account.device d ON d.device_id=p.device_id
            WHERE p.user_id=:user
            {lock_clause}
        """),
                {"user": user_id},
            )
            .mappings()
            .one_or_none()
        )

    @staticmethod
    def _renew(
        session: Session,
        args: dict[str, Any],
        lease_id: UUID,
        now: datetime,
        *,
        keep_checkpoint: bool,
    ) -> dict[str, object]:
        session.execute(
            text("""
            UPDATE account.online_playback
            SET device_id=:device, lease_id=:lease, expires_at=:until,
                requested_device_id=NULL, request_expires_at=NULL,
                checkpoint=COALESCE(NULLIF(CAST(:checkpoint AS jsonb), 'null'::jsonb),
                    CASE WHEN :keep THEN checkpoint ELSE NULL END)
            WHERE user_id=:user
        """),
            {
                **args,
                "lease": lease_id,
                "until": now + timedelta(seconds=LEASE_SECONDS),
                "keep": keep_checkpoint,
            },
        )
        return {"state": "granted", "lease_id": str(lease_id), "lease_ms": LEASE_SECONDS * 1000}
