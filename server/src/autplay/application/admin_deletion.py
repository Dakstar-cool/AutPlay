"""OWNER decisions for the existing 720-hour, independently recorded purge pipeline."""

from dataclasses import replace
from datetime import datetime, timedelta
from uuid import UUID

from sqlalchemy import select, text
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.account_recovery import revoke_account_authority
from autplay.adapters.postgresql.device_identifier_reservations import device_identifier_reserved
from autplay.adapters.postgresql.models import AuditEventRow, UserAccountRow
from autplay.adapters.postgresql.models.account_deletion import AccountDeletionRequestRow
from autplay.adapters.postgresql.models.profile_pairing import ServerInstanceRow
from autplay.adapters.postgresql.models.public_id import PublicIdRegistrationRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow, WebTerminalReceiptRow
from autplay.adapters.postgresql.resource_limits import lock_resource_admission
from autplay.adapters.postgresql.retained_deletion_reservations import DeletionReservationReplay
from autplay.application.account_recovery import database_now
from autplay.application.deletion_request_evidence import (
    initial_receipt_sha256,
    locked_owner_history,
)
from autplay.application.sync import _acquire_sync_owner_publish_lock
from autplay.domain.admin_commands import AdminCommand
from autplay.domain.auth import AccountRole
from autplay.domain.privacy_deletion import DeletionRequestEvidence
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.ports.privacy_deletion import DeletionRequestLedger

_REQUEST = "web.managed_deletion_requested"
_CANCEL = "web.managed_deletion_cancelled"


def _require_current(actor: WebActor, web: WebSessionRow, now: datetime) -> None:
    if (
        web.user_id != actor.user_id
        or web.server_instance_id != actor.server_instance_id
        or web.token_generation != actor.token_generation
        or web.revoked_at is not None
        or min(
            web.idle_expires_at,
            web.absolute_expires_at,
            web.token_issued_at + timedelta(minutes=15),
        )
        <= now
    ):
        raise WebAdminError("authentication_required")


def _lock(
    session: Session, actor: WebActor, target: UUID
) -> tuple[ServerInstanceRow, UserAccountRow, WebSessionRow]:
    if actor.role is not AccountRole.OWNER or actor.user_id == target:
        raise WebAdminError("forbidden")
    identity = session.get(ServerInstanceRow, actor.server_instance_id, with_for_update=True)
    lock_resource_admission(session)
    _acquire_sync_owner_publish_lock(session, target)
    accounts = {
        row.user_id: row
        for row in session.scalars(
            select(UserAccountRow)
            .where(UserAccountRow.user_id.in_((actor.user_id, target)))
            .order_by(UserAccountRow.user_id)
            .with_for_update()
        )
    }
    owners = session.scalars(
        select(UserAccountRow.user_id)
        .where(
            UserAccountRow.status == "ACTIVE",
            UserAccountRow.deleted_at.is_(None),
            UserAccountRow.role == "OWNER",
        )
        .limit(2)
    ).all()
    account = accounts.get(target)
    web = session.get(WebSessionRow, actor.web_session_id, with_for_update=True)
    if (
        identity is None
        or owners != [actor.user_id]
        or account is None
        or account.role == "OWNER"
        or account.deleted_at is not None
        or web is None
    ):
        raise WebAdminError("forbidden")
    _require_current(actor, web, database_now(session))
    return identity, account, web


class AdminDeletionService:
    def __init__(
        self,
        sessions: sessionmaker[Session],
        ledger: DeletionRequestLedger,
        *,
        accept_requests: bool = True,
    ) -> None:
        self.accept_requests = accept_requests
        self.sessions, self.ledger = sessions, ledger

    def execute(
        self,
        command: AdminCommand,
        *,
        confirm_label: str | None = None,
        cancellation: UUID | None = None,
    ) -> None:
        actor, target, operation = command.actor, command.target_id, command.operation_id
        if command.managed_user_id != target or (confirm_label is None) == (cancellation is None):
            raise WebAdminError("forbidden")
        if not cancellation and not self.accept_requests:
            raise WebAdminError("forbidden")
        action = _CANCEL if cancellation else _REQUEST
        digest = command.request_sha256.hex()
        with self.sessions.begin() as session:
            identity, account, web = _lock(session, actor, target)
            receipt = session.get(WebTerminalReceiptRow, operation, with_for_update=True)
            if receipt is not None:
                if (
                    receipt.server_instance_id != actor.server_instance_id
                    or receipt.user_id != actor.user_id
                    or receipt.web_session_id != actor.web_session_id
                    or receipt.token_generation != actor.token_generation
                    or receipt.action != action
                    or receipt.target_type != "USER_ACCOUNT"
                    or receipt.target_id != target
                    or receipt.request_sha256 != command.request_sha256
                    or receipt.outcome != "APPLIED"
                ):
                    raise WebAdminError("operation_conflict")
                locked_owner_history(session, self.ledger, target)
                return
            if account.row_version != command.expected_account_version:
                raise WebAdminError("operation_conflict")
            history = locked_owner_history(
                session,
                self.ledger,
                target,
                retry_request=operation if cancellation is None else None,
                retry_cancel=(cancellation, operation, digest) if cancellation else None,
            )
            if cancellation:
                row = session.get(AccountDeletionRequestRow, cancellation, with_for_update=True)
                if (
                    row is None
                    or row.contract_version != "admin-v1"
                    or row.user_id != target
                    or row.server_instance_id != actor.server_instance_id
                    or row.state != "PENDING"
                    or account.status != "DELETION_PENDING"
                    or row.authority_generation != account.authority_generation
                    or row.admin_previous_status not in {"ACTIVE", "SUSPENDED", "DISABLED"}
                ):
                    raise WebAdminError("operation_conflict")
                parent = history[cancellation]
                at = parent.cancelled_at or database_now(session)
                evidence = replace(
                    parent,
                    cancel_operation_id=operation,
                    cancel_request_sha256=digest,
                    cancelled_at=at,
                )
                replay = DeletionReservationReplay(
                    target, cancellation, digest, cancel_operation_id=operation
                )
                original = row.admin_previous_status
            else:
                if (
                    account.status not in {"ACTIVE", "SUSPENDED", "DISABLED"}
                    or session.scalar(
                        select(AccountDeletionRequestRow.deletion_request_id).where(
                            AccountDeletionRequestRow.user_id == target,
                            AccountDeletionRequestRow.state.in_(("PENDING", "PURGING")),
                        )
                    )
                    is not None
                ):
                    raise WebAdminError("operation_conflict")
                public_id = session.scalar(
                    select(PublicIdRegistrationRow.public_id)
                    .where(PublicIdRegistrationRow.user_id == target)
                    .with_for_update()
                )
                if confirm_label != (f"@{public_id}" if public_id else str(target)):
                    raise WebAdminError("confirmation_mismatch")
                at = (
                    history[operation].decided_at if operation in history else database_now(session)
                )
                row = AccountDeletionRequestRow(
                    deletion_request_id=operation,
                    user_id=target,
                    server_instance_id=identity.server_instance_id,
                    identity_epoch=identity.identity_epoch,
                    identity_thumbprint_sha256=identity.identity_thumbprint_sha256,
                    request_sha256=command.request_sha256,
                    authority_generation=account.authority_generation + 1,
                    requested_at=at,
                    cancel_before=at + timedelta(hours=720),
                    state="PENDING",
                    revision=1,
                    contract_version="admin-v1",
                    admin_previous_status=account.status,
                )
                evidence = DeletionRequestEvidence(
                    self.ledger.owner_tag(target),
                    operation,
                    digest,
                    initial_receipt_sha256(row),
                    "ATTEMPTED",
                    at,
                )
                replay = DeletionReservationReplay(
                    target, operation, digest, evidence.receipt_sha256
                )
                original = account.status
            if device_identifier_reserved(session, operation, deletion_replay=replay):
                raise WebAdminError("operation_conflict")
            now = database_now(session)
            _require_current(actor, web, now)
            if now >= row.cancel_before or now < at:
                raise WebAdminError("operation_conflict")
            reason = "OWNER_DELETION_CANCELLED" if cancellation else "OWNER_DELETION_CONFIRMED"
            session.add(
                WebTerminalReceiptRow(
                    operation_id=operation,
                    server_instance_id=actor.server_instance_id,
                    user_id=actor.user_id,
                    web_session_id=actor.web_session_id,
                    token_generation=actor.token_generation,
                    token_sha256=web.token_sha256,
                    action=action,
                    target_type="USER_ACCOUNT",
                    target_id=target,
                    reason_code=reason,
                    request_sha256=command.request_sha256,
                    outcome="APPLIED",
                    terminal_at=at,
                    receipt_expires_at=web.absolute_expires_at + timedelta(minutes=5),
                )
            )
            session.flush()
            if cancellation:
                account.status, account.updated_at = original, now
                row.state, row.revision, row.cancelled_at, row.cancel_operation_id = (
                    "CANCELLED",
                    2,
                    at,
                    operation,
                )
            else:
                revoke_account_authority(session, account, now)
                account.status = "DELETION_PENDING"
                session.add(row)
            session.add(
                AuditEventRow(
                    occurred_at=now,
                    actor_type="ADMIN",
                    actor_user_id=actor.user_id,
                    actor_device_id=None,
                    action=action,
                    target_type="USER_ACCOUNT",
                    target_id=target,
                    request_id=operation,
                    reason_code=reason,
                    metadata_sanitized={"revision": row.revision},
                )
            )
            # Validate lifecycle and proof triggers before the independent write.
            # Commit cannot make the authority change visible without this evidence.
            session.flush()
            session.execute(text("SET CONSTRAINTS ALL IMMEDIATE"))
            self.ledger.request_record(evidence)
            final = database_now(session)
            _require_current(actor, web, final)
            if final >= row.cancel_before:
                raise WebAdminError("operation_conflict")
