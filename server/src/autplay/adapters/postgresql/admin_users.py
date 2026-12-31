"""Owner-only projections for accounts on the local server."""

from datetime import datetime
from typing import Any
from uuid import UUID

from sqlalchemy import (
    Select,
    String,
    and_,
    cast,
    exists,
    func,
    literal,
    or_,
    select,
    text,
    tuple_,
    union_all,
)
from sqlalchemy.orm import Session, sessionmaker
from sqlalchemy.sql import CompoundSelect

from autplay.adapters.postgresql.models import DeviceRow, UserAccountRow, UserSessionRow
from autplay.adapters.postgresql.models.account_deletion import AccountDeletionRequestRow
from autplay.adapters.postgresql.models.audit import AuditEventRow
from autplay.adapters.postgresql.models.profile_pairing import TrustedDeviceKeyRow
from autplay.adapters.postgresql.models.public_access import AccountProvisioningLinkRow
from autplay.adapters.postgresql.models.public_id import PublicIdRegistrationRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow
from autplay.adapters.postgresql.resource_policy import SqlAlchemyResourcePolicyRepository
from autplay.domain.admin_users import (
    AccountSort,
    ManagedAccount,
    ManagedAccountDetails,
    ManagedAccountPage,
    ManagedAction,
    ManagedDeletion,
    ManagedDevice,
    ManagedSession,
)
from autplay.domain.auth import AccountRole
from autplay.domain.resource_admission import AccountLimits, ResourceAdmissionError
from autplay.domain.resource_policy import QuotaUsageSummary
from autplay.domain.web_admin import WebActor, WebAdminError

_PAGE_SIZE = 50


def _accounts() -> Select[tuple[UserAccountRow, str]]:
    return (
        select(UserAccountRow, PublicIdRegistrationRow.public_id)
        .outerjoin(
            PublicIdRegistrationRow, PublicIdRegistrationRow.user_id == UserAccountRow.user_id
        )
        .where(UserAccountRow.deleted_at.is_(None))
    )


def _account(row: UserAccountRow, public_id: str | None) -> ManagedAccount:
    return ManagedAccount(
        row.user_id, public_id, row.role, row.status, row.created_at, row.row_version
    )


def _devices(target: UUID) -> Select[tuple[DeviceRow, bool]]:
    trusted = exists().where(
        TrustedDeviceKeyRow.user_id == target,
        TrustedDeviceKeyRow.device_key_thumbprint_sha256 == DeviceRow.public_key_thumbprint_sha256,
        TrustedDeviceKeyRow.removed_at.is_(None),
    )
    return select(DeviceRow, trusted).where(DeviceRow.user_id == target)


def _device(row: DeviceRow, trusted: bool) -> ManagedDevice:
    return ManagedDevice(
        row.device_id,
        row.device_name,
        row.platform,
        row.last_seen_at,
        row.revoked_at is not None,
        row.app_version,
        trusted,
    )


def _authorize(actor: WebActor, session: Session) -> datetime:
    if actor.role is not AccountRole.OWNER:
        raise WebAdminError("forbidden")
    session.execute(text("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY"))
    now = func.statement_timestamp()
    observed_at = session.scalar(
        select(now)
        .select_from(WebSessionRow)
        .join(UserAccountRow, UserAccountRow.user_id == WebSessionRow.user_id)
        .where(
            WebSessionRow.web_session_id == actor.web_session_id,
            WebSessionRow.user_id == actor.user_id,
            WebSessionRow.server_instance_id == actor.server_instance_id,
            WebSessionRow.token_generation == actor.token_generation,
            WebSessionRow.revoked_at.is_(None),
            WebSessionRow.idle_expires_at > now,
            WebSessionRow.absolute_expires_at > now,
            UserAccountRow.role == "OWNER",
            UserAccountRow.status == "ACTIVE",
            UserAccountRow.deleted_at.is_(None),
        )
    )
    if not isinstance(observed_at, datetime):
        raise WebAdminError("authentication_required")
    owners = session.scalars(
        select(UserAccountRow.user_id).where(
            UserAccountRow.role == "OWNER",
            UserAccountRow.status == "ACTIVE",
            UserAccountRow.deleted_at.is_(None),
        )
    ).all()
    if owners != [actor.user_id]:
        raise WebAdminError("forbidden")
    return observed_at


class SqlAlchemyAdminUsers:
    def __init__(self, sessions: sessionmaker[Session]) -> None:
        self._sessions = sessions

    def page(
        self,
        actor: WebActor,
        after: UUID | None = None,
        *,
        before: UUID | None = None,
        identity: str = "",
        role: str = "",
        status: str = "",
        sort: AccountSort | None = None,
        descending: bool = False,
    ) -> ManagedAccountPage:
        with self._sessions.begin() as session:
            _authorize(actor, session)
            query = _accounts()
            filters = []
            if identity:
                try:
                    account_id = UUID(identity)
                except ValueError:
                    login = identity.removeprefix("@").lower()
                    filters.append(
                        PublicIdRegistrationRow.public_id.contains(login, autoescape=True)
                        if login
                        else PublicIdRegistrationRow.public_id == ""
                    )
                else:
                    filters.append(UserAccountRow.user_id == account_id)
            if role:
                filters.append(UserAccountRow.role == role)
            if status:
                filters.append(UserAccountRow.status == status)
            # Count the whole directory and the selection before applying either cursor.
            counts = session.execute(
                query.with_only_columns(
                    UserAccountRow.status,
                    func.count(),
                    func.count().filter(*filters) if filters else func.count(),
                ).group_by(UserAccountRow.status)
            ).all()
            query = query.where(*filters)
            backwards = before is not None
            cursor = before if backwards else after
            reverse = descending != backwards
            account_id_column = UserAccountRow.user_id
            if sort is None:
                if cursor is not None:
                    query = query.where(
                        account_id_column < cursor if reverse else account_id_column > cursor
                    )
                query = query.order_by(account_id_column.desc() if reverse else account_id_column)
            else:
                key = {
                    AccountSort.IDENTITY: func.coalesce(
                        PublicIdRegistrationRow.public_id, cast(account_id_column, String)
                    ),
                    AccountSort.ROLE: UserAccountRow.role,
                    AccountSort.STATUS: UserAccountRow.status,
                    AccountSort.CREATED: UserAccountRow.created_at,
                }[sort]
                if cursor is not None:
                    # Include soft-deleted accounts so their existing page links can advance.
                    marker = session.execute(
                        select(key)
                        .select_from(UserAccountRow)
                        .outerjoin(
                            PublicIdRegistrationRow,
                            PublicIdRegistrationRow.user_id == account_id_column,
                        )
                        .where(account_id_column == cursor)
                    ).one_or_none()
                    if marker is not None:
                        position = tuple_(key, account_id_column)
                        boundary = tuple_(literal(marker[0]), literal(cursor))
                        query = query.where(position < boundary if reverse else position > boundary)
                query = query.order_by(
                    key.desc() if reverse else key.asc(),
                    account_id_column.desc() if reverse else account_id_column.asc(),
                )
            rows = session.execute(query.limit(_PAGE_SIZE + 1)).all()
            accounts = tuple(_account(row, public_id) for row, public_id in rows[:_PAGE_SIZE])
            if backwards:
                accounts = accounts[::-1]
            more = len(rows) > _PAGE_SIZE
            has_previous = more if backwards else after is not None
            has_next = backwards or more
            return ManagedAccountPage(
                accounts=accounts,
                next_after=accounts[-1].user_id if accounts and has_next else None,
                previous_before=accounts[0].user_id if accounts and has_previous else None,
                status_totals=tuple((state, total) for state, total, _ in counts),
                matched=sum(matched for _, _, matched in counts),
            )

    def details(
        self,
        actor: WebActor,
        target: UUID,
        *,
        device_after: UUID | None = None,
        session_after: UUID | None = None,
    ) -> ManagedAccountDetails:
        with self._sessions.begin() as session:
            repository = SqlAlchemyResourcePolicyRepository(session)
            now = _authorize(actor, session)
            match = session.execute(
                _accounts().where(UserAccountRow.user_id == target)
            ).one_or_none()
            if match is None:
                raise WebAdminError("forbidden")
            account = _account(*match)
            device_query = _devices(target)
            device_count = (
                session.scalar(
                    select(func.count())
                    .select_from(DeviceRow)
                    .where(DeviceRow.user_id == target, DeviceRow.revoked_at.is_(None))
                )
                or 0
            )
            can_edit_quota = actor.user_id == target or bool(
                session.scalar(
                    select(
                        exists().where(
                            AccountProvisioningLinkRow.user_id == target,
                            AccountProvisioningLinkRow.issued_by_user_id == actor.user_id,
                        )
                    )
                )
            )
            deletion = _deletion(session, account, now)
            actions = _actions(session, actor, target)
            if device_after is not None:
                device_query = device_query.where(DeviceRow.device_id > device_after)
            devices = session.execute(
                device_query.order_by(DeviceRow.device_id).limit(_PAGE_SIZE + 1)
            ).all()
            sessions, next_session, active_sessions = self._sessions_page(
                session, actor, target, session_after, now
            )
            limits: AccountLimits | None
            usage: QuotaUsageSummary | None
            try:
                editor = repository.editor(target, now)
                limits, usage = editor.policy.effective, editor.usage
            except ResourceAdmissionError:
                limits = usage = None
            return ManagedAccountDetails(
                account,
                tuple(_device(*device) for device in devices[:_PAGE_SIZE]),
                sessions,
                limits,
                usage,
                devices[_PAGE_SIZE - 1][0].device_id if len(devices) > _PAGE_SIZE else None,
                next_session,
                device_count,
                active_sessions,
                actions,
                can_edit_quota,
                deletion,
            )

    def device(self, actor: WebActor, account: UUID, device: UUID) -> ManagedDevice:
        with self._sessions.begin() as session:
            _authorize(actor, session)
            row = session.execute(
                _devices(account).where(DeviceRow.device_id == device)
            ).one_or_none()
            if row is None:
                raise WebAdminError("forbidden")
            return _device(*row)

    def session(
        self, actor: WebActor, account: UUID, identifier: UUID, *, browser: bool
    ) -> ManagedSession:
        with self._sessions.begin() as session:
            now = _authorize(actor, session)
            query = self._session_query(actor, account).subquery()
            found = session.execute(
                select(query).where(
                    query.c.session_id == identifier,
                    (query.c.kind == "BROWSER") if browser else (query.c.kind != "BROWSER"),
                    query.c.revoked_at.is_(None),
                    query.c.expires_at > now,
                )
            ).one_or_none()
            if found is None:
                raise WebAdminError("forbidden")
            return ManagedSession(
                found.kind,
                found.device_name,
                "active",
                found.issued_at,
                found.expires_at,
                identifier,
            )

    @staticmethod
    def _sessions_page(
        session: Session, actor: WebActor, target: UUID, after: UUID | None, now: datetime
    ) -> tuple[tuple[ManagedSession, ...], UUID | None, int]:
        combined = SqlAlchemyAdminUsers._session_query(actor, target).subquery()
        active = (
            session.scalar(
                select(func.count())
                .select_from(combined)
                .where(
                    combined.c.revoked_at.is_(None),
                    combined.c.expires_at > now,
                )
            )
            or 0
        )
        query = select(combined)
        if after is not None:
            query = query.where(combined.c.session_id > after)
        rows = session.execute(query.order_by(combined.c.session_id).limit(_PAGE_SIZE + 1)).all()
        items = tuple(
            ManagedSession(
                row.kind,
                row.device_name,
                "revoked"
                if row.revoked_at is not None
                else "expired"
                if row.expires_at <= now
                else "active",
                row.issued_at,
                row.expires_at,
                row.session_id,
            )
            for row in rows[:_PAGE_SIZE]
        )
        return items, rows[_PAGE_SIZE - 1].session_id if len(rows) > _PAGE_SIZE else None, active

    @staticmethod
    def _session_query(actor: WebActor, target: UUID) -> CompoundSelect[Any]:
        android = (
            select(
                UserSessionRow.session_id.label("session_id"),
                (literal("ANDROID_") + UserSessionRow.session_mode).label("kind"),
                DeviceRow.device_name.label("device_name"),
                UserSessionRow.issued_at.label("issued_at"),
                UserSessionRow.expires_at.label("expires_at"),
                UserSessionRow.revoked_at.label("revoked_at"),
            )
            .join(DeviceRow, DeviceRow.device_id == UserSessionRow.device_id)
            .where(UserSessionRow.user_id == target, DeviceRow.user_id == target)
        )
        browser = select(
            WebSessionRow.web_session_id,
            literal("BROWSER"),
            literal(None),
            WebSessionRow.issued_at,
            func.least(WebSessionRow.idle_expires_at, WebSessionRow.absolute_expires_at),
            WebSessionRow.revoked_at,
        ).where(
            WebSessionRow.user_id == target,
            WebSessionRow.server_instance_id == actor.server_instance_id,
        )
        return union_all(android, browser)


def _deletion(session: Session, account: ManagedAccount, now: datetime) -> ManagedDeletion | None:
    if account.status not in {"DELETION_PENDING", "DISABLED"}:
        return None
    d = AccountDeletionRequestRow
    row = session.execute(
        select(
            d.deletion_request_id,
            d.requested_at,
            d.cancel_before,
            d.state,
            d.contract_version,
            d.admin_previous_status,
        ).where(d.user_id == account.user_id, d.state.in_(("PENDING", "PURGING")))
    ).one_or_none()
    if row is None:
        return None
    managed = row.contract_version == "admin-v1"
    return ManagedDeletion(
        row.deletion_request_id,
        row.requested_at,
        row.cancel_before,
        row.state,
        row.admin_previous_status,
        managed,
        managed
        and row.state == "PENDING"
        and now < row.cancel_before
        and account.status == "DELETION_PENDING",
    )


def _actions(session: Session, actor: WebActor, target: UUID) -> tuple[ManagedAction, ...]:
    # Only this owner's administrative decisions. No raw payloads or user activity.
    event = AuditEventRow
    rows = session.execute(
        select(event.occurred_at, event.action)
        .where(
            event.actor_user_id == actor.user_id,
            or_(
                and_(
                    event.target_type == "USER_ACCOUNT",
                    event.target_id == target,
                    event.action.in_(
                        (
                            "web.managed_account_suspended",
                            "web.managed_account_restored",
                            "web.managed_account_disabled",
                            "web.managed_deletion_requested",
                            "web.managed_deletion_cancelled",
                            "web.managed_sessions_revoked",
                        )
                    ),
                ),
                and_(
                    event.action == "web.managed_device_revoked",
                    event.target_type == "DEVICE",
                    event.target_id.in_(
                        select(DeviceRow.device_id).where(DeviceRow.user_id == target)
                    ),
                ),
                and_(
                    event.action == "web.managed_session_revoked",
                    event.target_type == "USER_SESSION",
                    event.target_id.in_(
                        select(UserSessionRow.session_id).where(UserSessionRow.user_id == target)
                    ),
                ),
                and_(
                    event.action == "web.managed_browser_session_revoked",
                    event.target_type == "WEB_SESSION",
                    event.target_id.in_(
                        select(WebSessionRow.web_session_id).where(
                            WebSessionRow.user_id == target,
                            WebSessionRow.server_instance_id == actor.server_instance_id,
                        )
                    ),
                ),
            ),
        )
        .order_by(event.occurred_at.desc(), event.audit_event_id.desc())
        .limit(8)
    )
    return tuple(ManagedAction(*row) for row in rows)
