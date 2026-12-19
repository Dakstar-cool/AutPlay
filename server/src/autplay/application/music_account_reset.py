"""Account-music reset and the barrier for devices carrying the previous journal."""

from __future__ import annotations

from hashlib import md5
from uuid import UUID

from sqlalchemy import delete, select, text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import (
    ArtistSubscriptionRow,
    DeviceRow,
    FollowAdditionRow,
    FollowPolicyRow,
    UserAccountRow,
    UserSessionRow,
)
from autplay.adapters.postgresql.models.sync import DeviceSyncCursorRow
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.application.account_recovery import database_now
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.domain.auth import Principal


class MusicResetConflict(Exception):
    pass


def music_reset_generations(session: Session, actor: Principal) -> tuple[UUID | None, UUID | None]:
    row = session.execute(
        select(
            text("to_jsonb(user_account)->>'music_reset_id'"),
            text("to_jsonb(device)->>'music_reset_id'"),
        )
        .select_from(UserAccountRow)
        .join(DeviceRow, DeviceRow.user_id == UserAccountRow.user_id)
        .where(UserAccountRow.user_id == actor.user_id, DeviceRow.device_id == actor.device_id)
    ).one_or_none()
    if row is None:
        return None, None
    return UUID(row[0]) if row[0] else None, UUID(row[1]) if row[1] else None


def pending_music_reset(session: Session, actor: Principal) -> UUID | None:
    account, device = music_reset_generations(session, actor)
    return account if account != device else None


def music_reset_journal_epoch(operation: UUID, device: UUID) -> UUID:
    seed = f"autplay-music-reset:{operation}:{device}".encode()
    return UUID(bytes=md5(seed, usedforsecurity=False).digest(), version=3)


class MusicAccountReset:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self.sessions = sessions

    def status(self, actor: Principal) -> dict[str, object]:
        with self.sessions() as session:
            account, device = music_reset_generations(session, actor)
            return self._status(account, account != device)

    def start(self, actor: Principal, operation: UUID, expected: UUID | None) -> dict[str, object]:
        with self.sessions.begin() as session:
            lock_resource_admission(session)
            # Push owns its cursor before it obtains the owner publish lock.
            session.scalars(
                select(DeviceSyncCursorRow.device_id)
                .where(DeviceSyncCursorRow.user_id == actor.user_id)
                .order_by(DeviceSyncCursorRow.device_id)
                .with_for_update()
            ).all()
            _acquire_sync_owner_publish_lock(session, actor.user_id)
            account, device = self._authority(session, actor)
            if account.music_reset_id == operation:
                return self._status(operation, device.music_reset_id != operation)
            if account.music_reset_id != expected or device.music_reset_id != expected:
                raise MusicResetConflict()
            session.execute(
                delete(FollowAdditionRow).where(FollowAdditionRow.user_id == actor.user_id)
            )
            session.execute(delete(FollowPolicyRow).where(FollowPolicyRow.user_id == actor.user_id))
            session.execute(
                delete(ArtistSubscriptionRow).where(ArtistSubscriptionRow.user_id == actor.user_id)
            )
            session.execute(
                text("SELECT account.clear_music_account_data(:owner,:operation)"),
                {"owner": actor.user_id, "operation": operation},
            )
            return self._status(operation, True)

    def acknowledge(
        self, actor: Principal, operation: UUID, journal_epoch: UUID
    ) -> dict[str, object]:
        with self.sessions.begin() as session:
            lock_resource_admission(session)
            account, device = self._authority(session, actor)
            if account.music_reset_id != operation or journal_epoch != music_reset_journal_epoch(
                operation, actor.device_id
            ):
                raise MusicResetConflict()
            cursor = session.get(DeviceSyncCursorRow, actor.device_id)
            if device.music_reset_id == operation:
                if cursor is None or cursor.journal_epoch != journal_epoch:
                    raise MusicResetConflict()
            else:
                if cursor is not None:
                    raise MusicResetConflict()
                session.add(
                    DeviceSyncCursorRow(
                        device_id=actor.device_id,
                        user_id=actor.user_id,
                        journal_epoch=journal_epoch,
                    )
                )
                device.music_reset_id = operation
            return self._status(operation, False)

    @staticmethod
    def _authority(session: Session, actor: Principal) -> tuple[UserAccountRow, DeviceRow]:
        account = session.get(UserAccountRow, actor.user_id, with_for_update=True)
        device = session.get(DeviceRow, actor.device_id, with_for_update=True)
        login = session.get(UserSessionRow, actor.session_id, with_for_update=True)
        if (
            account is None
            or account.status != "ACTIVE"
            or account.deleted_at is not None
            or device is None
            or device.user_id != actor.user_id
            or device.revoked_at is not None
            or login is None
            or login.user_id != actor.user_id
            or login.device_id != actor.device_id
            or login.revoked_at is not None
            or login.expires_at <= database_now(session)
        ):
            raise MusicResetConflict()
        return account, device

    @staticmethod
    def _status(operation: UUID | None, pending: bool) -> dict[str, object]:
        return {"reset_id": str(operation) if operation else None, "pending": pending}
