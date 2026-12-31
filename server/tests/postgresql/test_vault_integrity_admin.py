"""Run signed AdminWeb commands all the way through CPU execution and the report."""

from uuid import UUID

import pytest
from autplay.adapters.postgresql.admin_commands import SqlAlchemyAdminCommandRepository
from autplay.adapters.postgresql.admin_views_runtime import SqlAlchemyAdminViewService
from autplay.adapters.postgresql.models import AuditEventRow
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.application.admin_commands import AdminCommandService
from autplay.application.web_admin import WebAdminService
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.runtime.web_security import RELEASE_SESSION_COOKIE
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from sqlalchemy import select
from starlette.testclient import TestClient

from .test_admin_jobs import _fields
from .test_vault_integrity_service import _insert
from .test_vault_integrity_service import sessions as sessions
from .test_vault_integrity_worker import _DATA, _cas, _Harness
from .test_vault_integrity_worker import controlled as controlled_fixture

controlled = controlled_fixture
pytestmark = pytest.mark.usefixtures("internal_io_budget")


def test_owner_repairs_missing_file_and_rechecks_in_the_panel(controlled: _Harness) -> None:
    h = controlled
    _insert(h.sessions, _DATA)
    origin = "https://admin.test"
    web = WebAdminService(
        SqlAlchemyWebAdminUnitOfWorkFactory(h.sessions), b"test-vault-integrity-browser-secret"
    )
    token = web.login(web.begin_login(), web.issue_invitation(h.actor.user_id).bearer, b"x" * 32)
    app = FastAPI()
    app.include_router(
        create_admin_web_router(
            web=web,
            views=SqlAlchemyAdminViewService(h.sessions),
            commands=AdminCommandService(SqlAlchemyAdminCommandRepository(h.sessions)),
            renderer=AdminTemplateRenderer(),
            origin=origin,
            source_secret=b"test-vault-integrity-browser-secret",
            integrity_jobs=h.queue,
        )
    )
    with TestClient(
        app, base_url=origin, follow_redirects=False, headers={"origin": origin}
    ) as client:
        client.cookies.set(RELEASE_SESSION_COOKIE, token.bearer.decode())
        path = "/admin/vault/integrity?lang=en"
        for action, counter in (
            ("VERIFY", "missing"),
            ("RESTORE", "restored"),
            ("REINDEX", "reindexed"),
            ("VERIFY", "healthy"),
        ):
            page = client.get(path + "&preview=" + action)
            assert page.status_code == 200
            fields = _fields(page.text)
            assert fields["action"] == action
            submitted = client.post(path, data=fields)
            assert submitted.status_code == 303
            url = submitted.headers["location"]
            assert 'data-state="QUEUED"' in client.get(url).text
            (job,) = h.queue.recent(token.actor, operation=UUID(fields["operation_id"]))
            result = h.execute(job)
            assert getattr(result.progress, counter) == 1
            assert 'data-state="COMPLETED"' in client.get(url).text
            repeated = client.post(path, data=fields)
            assert repeated.status_code == 303 and repeated.headers["location"] == url
            report = client.get("/admin/maintenance/report.json").json()
            assert report["vault_operations"][0]["counts"][counter] == 1
            counts = report["checks"]["vault"]["counts"]
            assert counts["missing_replicas"] == int(counter == "missing")
            assert counts["reindex_required"] == int(counter == "restored")
            summary = client.get("/admin/vault?lang=en")
            assert summary.status_code == 200
            assert ("preview=RESTORE" in summary.text) == (counter == "missing")
            assert ("preview=REINDEX" in summary.text) == (counter == "restored")
        assert _cas(h.primary).read_bytes() == _DATA
        with h.sessions() as session:
            actions = session.scalars(
                select(AuditEventRow.action).where(
                    AuditEventRow.action.in_(
                        ("web.vault_verify", "web.vault_restore", "web.vault_reindex")
                    )
                )
            ).all()
            assert sorted(actions) == [
                "web.vault_reindex",
                "web.vault_restore",
                "web.vault_verify",
                "web.vault_verify",
            ]
