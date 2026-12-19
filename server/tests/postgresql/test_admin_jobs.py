"""PostgreSQL and the real admin forms share one synthetic job scenario."""

from __future__ import annotations

import re
from concurrent.futures import ThreadPoolExecutor
from datetime import UTC, datetime, timedelta
from uuid import UUID, uuid4

import pytest
from autplay.adapters.postgresql.admin_commands import SqlAlchemyAdminCommandRepository
from autplay.adapters.postgresql.admin_views_runtime import SqlAlchemyAdminViewService
from autplay.adapters.postgresql.jobs_runtime import PostgresJobRepository
from autplay.adapters.postgresql.models import AuditEventRow, UserAccountRow
from autplay.adapters.postgresql.models.jobs import JobDependencyRow, JobRow
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.application.admin_commands import AdminCommandService
from autplay.application.web_admin import WebAdminService
from autplay.domain.auth import AccountRole
from autplay.domain.jobs import JobKey, LeaseTransition
from autplay.domain.web_admin import WebActor, WebAdminError
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from psycopg import Connection
from sqlalchemy import select
from starlette.testclient import TestClient

from .test_resource_admission_runtime import AdmissionHarness, play
from .test_resource_admission_runtime import admission as admission_fixture
from .test_web_admin_m6 import _seed_owner

admission = admission_fixture
_ORIGIN = "https://admin.test"
_POST = "/admin/jobs/selection?lang=en"


def _fields(html: str) -> dict[str, str]:
    return dict(re.findall(r'<input type="hidden" name="([^"]+)" value="([^"]+)"', html))


def test_scoped_jobs_rates_preview_concurrency_and_retry(
    admission: AdmissionHarness, database_connection: Connection[object]
) -> None:
    owner, instance = _seed_owner(database_connection)
    admin, user = uuid4(), uuid4()
    sessions = admission.sessions
    web = WebAdminService(SqlAlchemyWebAdminUnitOfWorkFactory(sessions))
    commands = AdminCommandService(SqlAlchemyAdminCommandRepository(sessions))
    views = SqlAlchemyAdminViewService(sessions)
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=views,
            commands=commands,
            renderer=AdminTemplateRenderer(),
            origin=_ORIGIN,
            source_secret=b"test-selection-secret-for-qa-only-32bytes",
            acquisition_enabled=True,
        )
    )
    now = datetime.now(UTC)
    kind = "music.metadata.enrich"
    active, waiting, required, child, failed, paused, other, private = [uuid4() for _ in range(8)]

    def job(
        key: UUID,
        state: str = "QUEUED",
        account: UUID = owner,
        job_type: str = kind,
        **extra: object,
    ) -> JobRow:
        return JobRow(
            job_id=key,
            job_type=job_type,
            user_id=account,
            state=state,
            schema_version=1,
            created_at=now - timedelta(hours=1),
            **extra,
        )

    with sessions.begin() as s:
        for subject, role in ((admin, "ADMIN"), (user, "USER")):
            s.add(UserAccountRow(user_id=subject, display_name="Synthetic", role=role))
        s.flush()
        s.add(job(active))
    with sessions.begin() as s:
        repo = PostgresJobRepository(s)
        (lease,) = repo.claim(
            worker_id="qa",
            supported=[JobKey(kind, 1)],
            lease_interval=timedelta(minutes=3),
            limit=1,
        )
        repo.save_checkpoint(
            lease.fence,
            {"stage": "UPLOADING", "checkpoint_at": (now - timedelta(seconds=12)).isoformat()},
            progress_current=40,
            progress_total=100,
        )
        for _ in range(2):
            s.add(
                job(
                    uuid4(),
                    "COMPLETED",
                    started_at=now - timedelta(seconds=50),
                    completed_at=now,
                    progress_current=100,
                    progress_total=100,
                )
            )
        s.add_all(
            [
                job(waiting, "RETRY_WAIT", scheduled_at=now + timedelta(minutes=3)),
                job(required),
                job(child),
                job(
                    failed,
                    "FAILED",
                    attempt_count=3,
                    completed_at=now,
                    error_code="provider_timeout",
                    error_detail={"detail": "private-detail"},
                ),
                job(paused, "PAUSED"),
                job(other, account=admin),
                job(private, account=user),
                job(
                    uuid4(),
                    "RETRY_WAIT",
                    job_type="music.internet.acquire",
                    priority=2,
                    resource_waiting=True,
                ),
                job(uuid4(), job_type="music.popular-release.track"),
                job(
                    uuid4(),
                    "FAILED",
                    admin,
                    error_code="secret-error-code",
                    error_detail={"detail": "raw-provider"},
                ),
                job(
                    uuid4(),
                    "COMPLETED",
                    admin,
                    started_at=now - timedelta(seconds=1),
                    completed_at=now,
                    progress_current=900,
                    progress_total=900,
                ),
            ]
        )
        s.flush()
        s.add(
            JobDependencyRow(
                job_id=child, depends_on_job_id=required, dependency_policy="REQUIRE_SUCCESS"
            )
        )
    admission.budget()
    admission.service.acquire(admission.actor(owner), play())
    with pytest.raises(ValueError, match="forbidden"):
        web.issue_invitation(user)
    with pytest.raises(WebAdminError, match="forbidden"):
        views.page(WebActor(instance, user, uuid4(), AccountRole.USER, 0), "jobs")

    def browser(who: UUID) -> TestClient:
        token = web.login(web.begin_login(), web.issue_invitation(who).bearer, who.bytes * 2)
        c = TestClient(app, base_url=_ORIGIN, follow_redirects=False, headers={"origin": _ORIGIN})
        c.cookies.set("__Host-autplay_admin", token.bearer.decode())
        return c

    def select_form(html: str, mode: str, *ids: UUID) -> dict[str, str]:
        fields = _fields(html)
        return {
            "operation_id": fields["operation_id"],
            "csrf_token": fields["csrf_token"],
            "mode": mode,
            **{f"pick_{key}": "1" for key in ids},
        }

    with browser(owner) as c, browser(admin) as staff:
        page = c.get("/admin/jobs?lang=en")
        assert page.status_code == 200
        html = page.text
        for label in (
            "Playback",
            "Manual downloads and imports",
            "Automatic downloads",
            "Maintenance",
            "Needs attention",
            "P0",
            "P1",
            "P4",
            "00:00:30",
            "Uploading",
            "Source timed out",
            "Waiting for capacity",
            "Waiting for a prerequisite",
            "automatic-download-history",
        ):
            assert label in html, label
        assert all(
            x not in html for x in ("private-detail", "secret-error-code", str(other), str(private))
        )
        assert "100 / 100" not in c.get("/admin/jobs?lang=en&hide=1").text
        mine = staff.get("/admin/jobs?lang=en").text
        assert str(other) in mine and str(active) not in mine and "raw-provider" not in mine
        assert "secret-error-code" not in mine and "automatic-download-history" not in mine
        assert "Active · 0" in mine and "Failed · 1" in mine
        assert c.post(_POST, data=select_form(html, "cancel", other)).status_code == 403
        assert staff.post(_POST, data=select_form(mine, "cancel", active)).status_code == 403
        assert staff.post(_POST, data=select_form(mine, "cancel", private)).status_code == 403
        own = staff.post(_POST, data=select_form(mine, "cancel", other))
        assert (
            own.status_code == 200 and staff.post(_POST, data=_fields(own.text)).status_code == 303
        )
        selection = select_form(html, "cancel", active, waiting, required, failed)
        assert c.post(_POST, data=selection | {"csrf_token": "invalid"}).status_code in (400, 403)
        invalid = c.post(_POST, data=select_form(html, "retry"))
        assert invalid.status_code == 400 and "1 to 20" in invalid.text
        assert "#" + str(active)[-8:] in html
        preview = c.post(_POST, data=selection)
        assert preview.status_code == 200
        for label, count in (
            ("Selected", 4),
            ("Will change", 2),
            ("Skipped due to dependencies", 1),
            ("Other ineligible jobs", 1),
        ):
            assert f"{label}</dt><dd>{count}</dd>" in preview.text
        confirm = _fields(preview.text)
        assert c.post(_POST, data=confirm | {"mode": "retry"}).status_code == 403
        with sessions() as s:
            assert s.get_one(JobRow, waiting).state == "RETRY_WAIT"
        second = c.post(
            _POST, data=select_form(c.get("/admin/jobs").text, "cancel", active, waiting)
        )
        assert second.status_code == 200

        def apply(form: dict[str, str]) -> int:
            return c.post(_POST, data=form).status_code

        with ThreadPoolExecutor(2) as workers:
            statuses = list(workers.map(apply, [confirm, _fields(second.text)]))
        assert sorted(statuses) == [303, 409]
        assert apply(confirm if statuses[0] == 303 else _fields(second.text)) == 303
        assert "Waiting for the worker to stop" in c.get("/admin/jobs?lang=en").text
        with sessions.begin() as s:
            assert s.get_one(JobRow, active).state == "RUNNING"
            assert (
                PostgresJobRepository(s).acknowledge_cancel(lease.fence)
                == LeaseTransition.CANCELLED
            )
        retry = c.post(
            _POST, data=select_form(c.get("/admin/jobs").text, "retry", failed, paused, waiting)
        )
        assert "Will change</dt><dd>1</dd>" in retry.text
        assert apply(_fields(retry.text)) == 303
        assert apply(_fields(retry.text)) == 303
        with sessions() as s:
            for key, expected in (
                (other, "CANCELLED"),
                (private, "QUEUED"),
                (active, "CANCELLED"),
                (waiting, "CANCELLED"),
                (required, "QUEUED"),
                (child, "QUEUED"),
                (paused, "PAUSED"),
                (failed, "QUEUED"),
            ):
                assert s.get_one(JobRow, key).state == expected
            assert s.get_one(JobRow, failed).attempt_count == 3
            audit = s.scalars(
                select(AuditEventRow).where(AuditEventRow.target_type == "JOB_SELECTION")
            ).all()
            assert sorted(e.action for e in audit) == [
                "web.jobs_cancel",
                "web.jobs_cancel",
                "web.jobs_retry",
            ]
            assert "private-detail" not in str([e.metadata_sanitized for e in audit])
