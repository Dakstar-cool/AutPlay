"""Owner-only projections for accounts on the local server."""

from datetime import datetime
from uuid import UUID

from sqlalchemy import Select, String, cast, func, literal, select, text, tuple_, union_all
from sqlalchemy.orm import Session, sessionmaker

from autplay.adapters.postgresql.models import DeviceRow, UserAccountRow, UserSessionRow
from autplay.adapters.postgresql.models.public_id import PublicIdRegistrationRow
from autplay.adapters.postgresql.models.web_admin import WebSessionRow
from autplay.adapters.postgresql.resource_policy import SqlAlchemyResourcePolicyRepository
from autplay.domain.admin_users import (
    AccountSort,
    ManagedAccount,
    ManagedAccountDetails,
    ManagedAccountPage,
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


def _device(row: DeviceRow) -> ManagedDevice:
    return ManagedDevice(
        row.device_id, row.device_name, row.platform, row.last_seen_at, row.revoked_at is not None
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
        identity: str = "",
        sort: AccountSort | None = None,
        descending: bool = False,
    ) -> ManagedAccountPage:
        with self._sessions.begin() as session:
            _authorize(actor, session)
            query = _accounts()
            if identity:
                try:
                    account_id = UUID(identity)
                except ValueError:
                    query = query.where(
                        PublicIdRegistrationRow.public_id == identity.removeprefix("@").lower()
                    )
                else:
                    query = query.where(UserAccountRow.user_id == account_id)
            account_id_column = UserAccountRow.user_id
            if sort is None:
                if after is not None:
                    query = query.where(account_id_column > after)
                query = query.order_by(account_id_column)
            else:
                key = {
                    AccountSort.IDENTITY: func.coalesce(
                        PublicIdRegistrationRow.public_id, cast(account_id_column, String)
                    ),
                    AccountSort.ROLE: UserAccountRow.role,
                    AccountSort.STATUS: UserAccountRow.status,
                    AccountSort.CREATED: UserAccountRow.created_at,
                }[sort]
                if after is not None:
                    # Include soft-deleted accounts so their existing page links can advance.
                    marker = session.execute(
                        select(key)
                        .select_from(UserAccountRow)
                        .outerjoin(
                            PublicIdRegistrationRow,
                            PublicIdRegistrationRow.user_id == account_id_column,
                        )
                        .where(account_id_column == after)
                    ).one_or_none()
                    if marker is not None:
                        position = tuple_(key, account_id_column)
                        boundary = tuple_(literal(marker[0]), literal(after))
                        query = query.where(
                            position < boundary if descending else position > boundary
                        )
                query = query.order_by(
                    key.desc() if descending else key.asc(),
                    account_id_column.desc() if descending else account_id_column.asc(),
                )
            rows = session.execute(query.limit(_PAGE_SIZE + 1)).all()
            accounts = tuple(_account(row, public_id) for row, public_id in rows[:_PAGE_SIZE])
            return ManagedAccountPage(
                accounts, accounts[-1].user_id if len(rows) > _PAGE_SIZE else None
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
            device_query = select(DeviceRow).where(DeviceRow.user_id == target)
            if device_after is not None:
                device_query = device_query.where(DeviceRow.device_id > device_after)
            devices = session.scalars(
                device_query.order_by(DeviceRow.device_id).limit(_PAGE_SIZE + 1)
            ).all()
            sessions, next_session = self._sessions_page(session, actor, target, session_after, now)
            limits: AccountLimits | None
            usage: QuotaUsageSummary | None
            try:
                editor = repository.editor(target, now)
                limits, usage = editor.policy.effective, editor.usage
            except ResourceAdmissionError:
                limits = usage = None
            return ManagedAccountDetails(
                account,
                tuple(_device(device) for device in devices[:_PAGE_SIZE]),
                sessions,
                limits,
                usage,
                devices[_PAGE_SIZE - 1].device_id if len(devices) > _PAGE_SIZE else None,
                next_session,
            )

    def device(self, actor: WebActor, account: UUID, device: UUID) -> ManagedDevice:
        with self._sessions.begin() as session:
            _authorize(actor, session)
            row = session.scalar(
                select(DeviceRow).where(DeviceRow.user_id == account, DeviceRow.device_id == device)
            )
            if row is None:
                raise WebAdminError("forbidden")
            return _device(row)

    @staticmethod
    def _sessions_page(
        session: Session, actor: WebActor, target: UUID, after: UUID | None, now: datetime
    ) -> tuple[tuple[ManagedSession, ...], UUID | None]:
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
        combined = union_all(android, browser).subquery()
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
            )
            for row in rows[:_PAGE_SIZE]
        )
        return items, rows[_PAGE_SIZE - 1].session_id if len(rows) > _PAGE_SIZE else None
