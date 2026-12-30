"""SQLAlchemy read adapter for the first bounded M6 administration surfaces."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import replace
from datetime import datetime, timedelta
from uuid import UUID

from sqlalchemy import (
    Select,
    SQLColumnExpression,
    and_,
    case,
    false,
    func,
    literal,
    or_,
    select,
    tuple_,
)
from sqlalchemy.orm import Session, load_only
from sqlalchemy.sql.elements import ColumnElement

from autplay.adapters.postgresql.models.account import DeviceRow, UserSessionRow
from autplay.adapters.postgresql.models.audit import AuditEventRow
from autplay.adapters.postgresql.models.importing import ImportEntryRow, ImportJobRow
from autplay.adapters.postgresql.models.jobs import JobRow
from autplay.adapters.postgresql.models.library import UserTrackRefRow
from autplay.adapters.postgresql.models.profile_pairing import (
    EnrollmentInvitationRow,
    ServerInstanceRow,
)
from autplay.adapters.postgresql.models.vault import (
    UploadSessionRow,
    VaultObjectRow,
)
from autplay.adapters.postgresql.models.web_admin import WebSessionRow
from autplay.adapters.postgresql.models.worker_health import WorkerHealthRow
from autplay.domain.admin_commands import QUEUE_CANCELLABLE_TYPES
from autplay.domain.admin_views import (
    AdminAuditItem,
    AdminConfirmationTarget,
    AdminDashboard,
    AdminDeviceItem,
    AdminImportItem,
    AdminInvitationItem,
    AdminJobQueue,
    AdminPage,
    AdminReviewItem,
    AdminSessionFilters,
    AdminSessionItem,
    AdminUnavailable,
    AdminVaultStatus,
    AdminWaitingJob,
    AdminWorkerHealth,
)
from autplay.domain.auth import AccountRole
from autplay.domain.web_admin import WebActor, WebAdminError

from .admin_jobs import jobs_page
from .admin_vault_issues import vault_issue_groups, vault_replica_findings


class PostgreSqlAdminViews:
    def __init__(self, session: Session) -> None:
        self._session = session

    def dashboard(self, actor: WebActor) -> AdminDashboard:
        row = self._session.scalar(
            select(ServerInstanceRow).where(
                ServerInstanceRow.server_instance_id == actor.server_instance_id
            )
        )
        if row is None:
            return AdminDashboard(
                "Unavailable", False, 0, False, postgresql_ready=True, vault_status="UNKNOWN"
            )
        vault = self._vault_status(actor)
        vault_status = (
            "DEGRADED"
            if (
                vault.unhealthy_replicas
                or vault.quarantined_objects
                or vault.uploads_quarantined
                or vault.uploads_failed
            )
            else "HEALTHY"
        )
        observation = self._session.get(WorkerHealthRow, actor.server_instance_id)
        worker = None
        worker_status = "UNKNOWN"
        if observation is not None:
            now = self._session.scalar(select(func.clock_timestamp()))
            assert now is not None
            age_seconds = (now - observation.observed_at).total_seconds()
            fresh = observation.running and 0 <= age_seconds <= 30
            active_jobs, queued_jobs = self._session.execute(
                select(
                    func.count().filter(JobRow.state == "RUNNING", JobRow.lease_deadline > now),
                    func.count().filter(JobRow.state.in_(("QUEUED", "RETRY_WAIT"))),
                ).where(
                    JobRow.user_id == actor.user_id,
                    JobRow.schema_version == 1,
                    JobRow.job_type.in_(
                        (
                            "vault.ingest",
                            "library.import",
                            "audio.standard_analysis",
                            "discovery.acquire",
                            "discovery.scan",
                        )
                    ),
                )
            ).one()
            worker = AdminWorkerHealth(
                observation.observed_at,
                fresh,
                observation.busy,
                observation.cpu_percent if fresh else None,
                observation.memory_bytes if fresh else None,
                observation.memory_limit_bytes if fresh else None,
                int(active_jobs),
                int(queued_jobs),
                max(0.0, 30 - age_seconds) if fresh else 0,
            )
            worker_status = "HEALTHY" if fresh else "UNAVAILABLE"
        return AdminDashboard(
            row.label_hint,
            True,
            row.capability_revision,
            False,
            postgresql_ready=True,
            worker_status=worker_status,
            vault_status=vault_status,
            worker=worker,
            vault=vault,
            queue=self._job_queue(actor),
        )

    def _job_queue(self, actor: WebActor) -> AdminJobQueue:
        # Count all visible waiting jobs before limiting the oldest sample.
        query = _waiting_jobs(actor).add_columns(
            func.count().filter(JobRow.state == "QUEUED").over().label("queued"),
            func.count()
            .filter(JobRow.state == "RETRY_WAIT", ~JobRow.resource_waiting)
            .over()
            .label("retry_wait"),
            func.count().filter(JobRow.resource_waiting).over().label("resource_wait"),
        )
        rows = self._session.execute(
            query.order_by(JobRow.created_at, JobRow.job_id).limit(5)
        ).all()
        if not rows:
            return AdminJobQueue()
        counts = rows[0]
        return AdminJobQueue(
            queued=counts.queued,
            retry_wait=counts.retry_wait,
            resource_wait=counts.resource_wait,
            oldest_jobs=self._waiting_job_items(actor, [(row[0], row[1]) for row in rows]),
        )

    def waiting_jobs(self, actor: WebActor, *, limit: int, after: str | None = None) -> AdminPage:
        query = _waiting_jobs(actor)
        if after is not None:
            marker_id = _cursor(after)
            marker = select(JobRow.created_at).where(JobRow.job_id == marker_id)
            if actor.role is not AccountRole.OWNER:
                marker = marker.where(JobRow.user_id == actor.user_id)
            query = query.where(
                tuple_(JobRow.created_at, JobRow.job_id)
                > tuple_(marker.correlate(None).scalar_subquery(), literal(marker_id))
            )
        rows = self._session.execute(
            query.order_by(JobRow.created_at, JobRow.job_id).limit(limit + 1)
        ).all()
        return AdminPage(
            self._waiting_job_items(actor, [(row[0], row[1]) for row in rows[:limit]]),
            str(rows[limit - 1][0].job_id) if len(rows) > limit else None,
        )

    def _waiting_job_items(
        self, actor: WebActor, rows: Sequence[tuple[JobRow, str | None]]
    ) -> tuple[AdminWaitingJob, ...]:
        references = {
            row.job_id: _track_ref(ref) for row, ref in rows if ref and row.user_id == actor.user_id
        }
        reference_ids = {ref for ref in references.values() if ref is not None}
        tracks: dict[tuple[UUID | None, UUID | None], str] = {}
        if reference_ids:
            tracks = {
                (ref.user_id, ref.user_track_ref_id): " · ".join(
                    value for value in (ref.raw_artist, ref.raw_title) if value
                )
                for ref in self._session.execute(
                    select(
                        UserTrackRefRow.user_id,
                        UserTrackRefRow.user_track_ref_id,
                        UserTrackRefRow.raw_artist,
                        UserTrackRefRow.raw_title,
                    ).where(
                        UserTrackRefRow.user_id == actor.user_id,
                        UserTrackRefRow.user_track_ref_id.in_(reference_ids),
                        UserTrackRefRow.deleted_at.is_(None),
                    )
                )
            }
        return tuple(
            _waiting_job(row, actor.user_id, tracks.get((row.user_id, references.get(row.job_id))))
            for row, _ in rows
        )

    def confirmation_target(
        self, actor: WebActor, action: str, target_id: UUID
    ) -> AdminConfirmationTarget:
        if action == "job":
            row = self._session.execute(
                _waiting_jobs(actor).where(JobRow.job_id == target_id)
            ).one_or_none()
            if row is not None:
                job = self._waiting_job_items(actor, [(row[0], row[1])])[0]
                if job.can_cancel:
                    return AdminConfirmationTarget(
                        job.job_id, "JOB", job.kind, job.track, job_version=row[0].row_version
                    )
            raise WebAdminError("forbidden")
        if action == "logout-current" and target_id == actor.web_session_id:
            return AdminConfirmationTarget(target_id, "CURRENT_BROWSER_SESSION")
        if action == "logout-all" and target_id == actor.user_id:
            return AdminConfirmationTarget(target_id, "ALL_BROWSER_SESSIONS")
        if action == "device":
            device_row = self._session.scalar(
                select(DeviceRow).where(
                    DeviceRow.device_id == target_id, DeviceRow.user_id == actor.user_id
                )
            )
            if device_row is not None:
                return AdminConfirmationTarget(target_id, "ANDROID_DEVICE", device_row.device_name)
        elif action == "invitation":
            invitation_row = self._session.scalar(
                select(EnrollmentInvitationRow).where(
                    EnrollmentInvitationRow.invitation_id == target_id,
                    EnrollmentInvitationRow.user_id == actor.user_id,
                )
            )
            if invitation_row is not None:
                return AdminConfirmationTarget(target_id, "ENROLLMENT_INVITATION")
        elif action == "session":
            session_row = self._session.scalar(
                select(UserSessionRow).where(
                    UserSessionRow.session_id == target_id,
                    UserSessionRow.user_id == actor.user_id,
                )
            )
            if session_row is not None:
                device = self._session.get(DeviceRow, session_row.device_id)
                return AdminConfirmationTarget(
                    target_id,
                    "ANDROID_SESSION",
                    device.device_name if device is not None else None,
                )
        elif action == "browser-session":
            browser_row = self._session.scalar(
                select(WebSessionRow).where(
                    WebSessionRow.web_session_id == target_id,
                    WebSessionRow.user_id == actor.user_id,
                    WebSessionRow.server_instance_id == actor.server_instance_id,
                )
            )
            if browser_row is not None:
                return AdminConfirmationTarget(target_id, "BROWSER_SESSION")
        raise WebAdminError("forbidden")

    def devices(self, actor: WebActor, *, limit: int, after: str | None = None) -> AdminPage:
        query = select(DeviceRow).where(
            DeviceRow.user_id == actor.user_id, DeviceRow.revoked_at.is_(None)
        )
        if after is not None:
            query = query.where(DeviceRow.device_id < _cursor(after))
        rows = self._session.scalars(
            query.order_by(DeviceRow.device_id.desc()).limit(limit + 1)
        ).all()
        items = tuple(
            AdminDeviceItem(row.device_id, row.device_name, row.platform, row.created_at)
            for row in rows[:limit]
        )
        return AdminPage(items, str(rows[limit - 1].device_id) if len(rows) > limit else None)

    def invitations(self, actor: WebActor, *, limit: int, after: str | None = None) -> AdminPage:
        query = select(EnrollmentInvitationRow).where(
            EnrollmentInvitationRow.user_id == actor.user_id
        )
        if after is not None:
            query = query.where(EnrollmentInvitationRow.invitation_id < _cursor(after))
        rows = self._session.scalars(
            query.order_by(EnrollmentInvitationRow.invitation_id.desc()).limit(limit + 1)
        ).all()
        items = tuple(
            AdminInvitationItem(
                row.invitation_id,
                row.issued_at,
                row.expires_at,
                row.cancelled_at is not None or row.consumed_at is not None,
            )
            for row in rows[:limit]
        )
        return AdminPage(items, str(rows[limit - 1].invitation_id) if len(rows) > limit else None)

    def audit(
        self, actor: WebActor, *, limit: int, after: str | None = None, search: str = ""
    ) -> AdminPage:
        query = (
            select(AuditEventRow)
            .options(
                load_only(
                    AuditEventRow.audit_event_id,
                    AuditEventRow.occurred_at,
                    AuditEventRow.action,
                    AuditEventRow.target_type,
                    AuditEventRow.reason_code,
                )
            )
            .where(
                or_(
                    AuditEventRow.actor_user_id == actor.user_id,
                    AuditEventRow.target_id == actor.user_id,
                )
            )
        )
        if search:
            query = query.where(
                or_(
                    AuditEventRow.action.icontains(search, autoescape=True),
                    AuditEventRow.target_type.icontains(search, autoescape=True),
                    AuditEventRow.reason_code.icontains(search, autoescape=True),
                )
            )
        if after is not None:
            query = query.where(AuditEventRow.audit_event_id < _cursor(after))
        rows = self._session.scalars(
            query.order_by(AuditEventRow.audit_event_id.desc()).limit(limit + 1)
        ).all()
        items = tuple(
            AdminAuditItem(row.occurred_at, row.action, row.target_type, row.reason_code)
            for row in rows[:limit]
        )
        return AdminPage(items, str(rows[limit - 1].audit_event_id) if len(rows) > limit else None)

    def sessions(
        self,
        actor: WebActor,
        *,
        limit: int,
        after: str | None = None,
        filters: AdminSessionFilters | None = None,
    ) -> AdminPage:
        filters = filters or AdminSessionFilters()
        now = self._session.scalar(select(func.statement_timestamp()))
        assert now is not None
        cursor = _cursor(after) if after is not None else None
        query = select(UserSessionRow).where(
            UserSessionRow.user_id == actor.user_id,
            *_session_conditions(
                UserSessionRow.revoked_at, UserSessionRow.expires_at, false(), filters, now
            ),
        )
        web_expiry = func.least(WebSessionRow.idle_expires_at, WebSessionRow.absolute_expires_at)
        web_query = select(WebSessionRow).where(
            WebSessionRow.user_id == actor.user_id,
            WebSessionRow.server_instance_id == actor.server_instance_id,
            *_session_conditions(
                WebSessionRow.revoked_at,
                web_expiry,
                WebSessionRow.web_session_id == actor.web_session_id,
                filters,
                now,
            ),
        )
        if cursor is not None:
            query = query.where(UserSessionRow.session_id < cursor)
            web_query = web_query.where(WebSessionRow.web_session_id < cursor)
        android_rows = self._session.scalars(
            query.order_by(UserSessionRow.session_id.desc()).limit(limit + 1)
        ).all()
        web_rows = self._session.scalars(
            web_query.order_by(WebSessionRow.web_session_id.desc()).limit(limit + 1)
        ).all()
        items = [
            AdminSessionItem(
                row.session_id,
                f"ANDROID_{row.session_mode}",
                _session_state(row.revoked_at, row.expires_at, now),
                row.issued_at,
                row.expires_at,
                False,
            )
            for row in android_rows
        ]
        items.extend(
            AdminSessionItem(
                row.web_session_id,
                "BROWSER",
                _session_state(
                    row.revoked_at, min(row.idle_expires_at, row.absolute_expires_at), now
                ),
                row.issued_at,
                min(row.idle_expires_at, row.absolute_expires_at),
                row.web_session_id == actor.web_session_id,
            )
            for row in web_rows
        )
        items.sort(key=lambda item: item.session_id, reverse=True)
        page = items[:limit]
        next_after = str(page[-1].session_id) if len(items) > limit else None
        return AdminPage(tuple(page), next_after)

    def jobs(
        self, actor: WebActor, *, limit: int, after: str | None = None, hide_completed: bool = False
    ) -> AdminPage:
        return jobs_page(
            self._session,
            actor,
            limit,
            _cursor(after) if after is not None else None,
            hide_completed,
        )

    def imports(self, actor: WebActor, *, limit: int, after: str | None = None) -> AdminPage:
        query = select(ImportJobRow).where(ImportJobRow.user_id == actor.user_id)
        if after is not None:
            query = query.where(ImportJobRow.import_job_id < _cursor(after))
        rows = self._session.scalars(
            query.order_by(ImportJobRow.import_job_id.desc()).limit(limit + 1)
        ).all()
        items = tuple(
            AdminImportItem(row.import_job_id, row.adapter_id, row.mode, row.created_at)
            for row in rows[:limit]
        )
        return AdminPage(items, str(rows[limit - 1].import_job_id) if len(rows) > limit else None)

    def review(self, actor: WebActor, *, limit: int, after: str | None = None) -> AdminPage:
        query = (
            select(ImportEntryRow)
            .join(ImportJobRow, ImportJobRow.import_job_id == ImportEntryRow.import_job_id)
            .where(
                ImportJobRow.user_id == actor.user_id,
                ImportEntryRow.match_status.in_(("REVIEW_REQUIRED", "INTEGRITY_CONFLICT")),
            )
        )
        if after is not None:
            query = query.where(ImportEntryRow.import_entry_id < _cursor(after))
        rows = self._session.scalars(
            query.order_by(ImportEntryRow.import_entry_id.desc()).limit(limit + 1)
        ).all()
        items = tuple(
            AdminReviewItem(
                row.import_entry_id,
                row.import_job_id,
                row.match_status,
            )
            for row in rows[:limit]
        )
        return AdminPage(items, str(rows[limit - 1].import_entry_id) if len(rows) > limit else None)

    def diagnostics(self, actor: WebActor, *, limit: int, after: str | None = None) -> AdminPage:
        return self.audit(actor, limit=limit, after=after)

    def vault(self, actor: WebActor) -> AdminVaultStatus:
        value = self._vault_status(actor)
        issues, truncated = vault_issue_groups(self._session, actor)
        return replace(value, issues=issues, issues_truncated=truncated)

    def _vault_status(self, actor: WebActor) -> AdminVaultStatus:
        object_count, committed_bytes, quarantined_objects, last_verified_at = (
            self._session.execute(
                select(
                    func.count(),
                    func.coalesce(
                        func.sum(VaultObjectRow.byte_size).filter(
                            VaultObjectRow.commit_status == "COMMITTED"
                        ),
                        0,
                    ),
                    func.count().filter(VaultObjectRow.commit_status == "QUARANTINED"),
                    func.max(VaultObjectRow.last_verified_at),
                ).select_from(VaultObjectRow)
            ).one()
        )
        findings = vault_replica_findings()
        status = findings.c.effective_status
        counts = {
            state: int(count)
            for state, count in self._session.execute(select(status, func.count()).group_by(status))
        }
        missing = counts.get("MISSING", 0)
        corrupt = counts.get("CORRUPT", 0)
        quarantined_replicas = counts.get("QUARANTINED", 0)
        reindex_required = counts.get("REINDEX_REQUIRED", 0)
        open_count = (
            self._session.scalar(
                select(func.count())
                .select_from(UploadSessionRow)
                .where(UploadSessionRow.user_id == actor.user_id, UploadSessionRow.state == "OPEN")
            )
            or 0
        )
        quarantined = (
            self._session.scalar(
                select(func.count())
                .select_from(UploadSessionRow)
                .where(
                    UploadSessionRow.user_id == actor.user_id,
                    UploadSessionRow.state == "QUARANTINED",
                )
            )
            or 0
        )
        failed = (
            self._session.scalar(
                select(func.count())
                .select_from(UploadSessionRow)
                .where(
                    UploadSessionRow.user_id == actor.user_id, UploadSessionRow.state == "FAILED"
                )
            )
            or 0
        )
        return AdminVaultStatus(
            int(object_count),
            int(committed_bytes),
            int(quarantined_objects),
            counts.get("AVAILABLE", 0),
            missing + corrupt + quarantined_replicas + reindex_required,
            open_count,
            quarantined,
            last_verified_at,
            False,
            missing,
            corrupt,
            quarantined_replicas,
            int(failed),
            reindex_required=reindex_required,
        )

    def recovery(self, actor: WebActor) -> AdminUnavailable:
        del actor
        return AdminUnavailable("recovery_evidence_unavailable")


def _waiting_jobs(actor: WebActor) -> Select[tuple[JobRow, str | None]]:
    ref = case(
        (JobRow.job_type == "music.metadata.enrich", JobRow.payload["user_track_ref_id"].astext),
        (
            JobRow.job_type.in_(("music.collection.track", "music.playlist.track")),
            JobRow.payload["ref"].astext,
        ),
    )
    query = (
        select(JobRow, ref)
        .options(
            load_only(
                JobRow.job_id,
                JobRow.job_type,
                JobRow.schema_version,
                JobRow.state,
                JobRow.created_at,
                JobRow.scheduled_at,
                JobRow.attempt_count,
                JobRow.resource_waiting,
                JobRow.user_id,
                JobRow.row_version,
                JobRow.cancel_requested_at,
            )
        )
        .where(JobRow.state.in_(("QUEUED", "RETRY_WAIT")))
    )
    if actor.role is not AccountRole.OWNER:
        query = query.where(JobRow.user_id == actor.user_id)
    return query


def _track_ref(raw: str) -> UUID | None:
    try:
        return UUID(raw)
    except ValueError:
        return None


def _waiting_job(row: JobRow, owner: UUID, track: str | None) -> AdminWaitingJob:
    return AdminWaitingJob(
        row.job_id,
        row.job_type,
        row.state,
        row.created_at,
        row.scheduled_at,
        row.attempt_count,
        row.resource_waiting,
        row.user_id == owner
        and row.schema_version == 1
        and row.job_type in QUEUE_CANCELLABLE_TYPES
        and row.cancel_requested_at is None,
        track or None,
    )


def _session_conditions(
    revoked_at: SQLColumnExpression[datetime | None],
    expires_at: SQLColumnExpression[datetime],
    current: SQLColumnExpression[bool],
    filters: AdminSessionFilters,
    now: datetime,
) -> tuple[ColumnElement[bool], ...]:
    # PostgreSQL LEAST ignores NULL revocations; expiry still ends an unrevoked session.
    conditions = [func.least(revoked_at, expires_at) >= now - timedelta(days=7)]
    active = and_(revoked_at.is_(None), expires_at > now)
    if filters.state == "ACTIVE":
        conditions.append(active)
    elif filters.state == "REVOKED":
        conditions.append(revoked_at.is_not(None))
    elif filters.state == "EXPIRED":
        conditions.append(and_(revoked_at.is_(None), expires_at <= now))
    if filters.expires == "expired":
        conditions.append(expires_at <= now)
    elif filters.expires in {"24h", "7d"}:
        horizon = timedelta(hours=24) if filters.expires == "24h" else timedelta(days=7)
        conditions.append(and_(expires_at > now, expires_at <= now + horizon))
    elif filters.expires == "later":
        conditions.append(expires_at > now + timedelta(days=7))
    if filters.current != "all":
        conditions.append(current.is_(filters.current == "yes"))
    can_revoke = and_(active, ~current)
    if filters.action == "revoke":
        conditions.append(can_revoke)
    elif filters.action == "none":
        conditions.append(~can_revoke)
    return tuple(conditions)


def _session_state(revoked_at: datetime | None, expires_at: datetime, now: datetime) -> str:
    if revoked_at is not None:
        return "REVOKED"
    return "EXPIRED" if expires_at <= now else "ACTIVE"


def _cursor(value: str) -> UUID:
    try:
        return UUID(value)
    except ValueError as error:
        raise ValueError("admin cursor is invalid") from error


__all__ = ("PostgreSqlAdminViews",)
