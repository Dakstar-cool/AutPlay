"""Loopback-only Playwright qualification for the optional M6 admin SSR UI.

Run from ``server`` with the disposable PostgreSQL root supplied by the canonical
environment::

    uv run --frozen pytest tests/postgresql/test_admin_web_playwright.py -q

The PostgreSQL fixture creates a randomly named migrated database and removes it
after the test.  The only durable output is a bounded, non-secret screenshot
set and manifest under ``docs/implementation/evidence/m6-admin-web``.
"""

from __future__ import annotations

import json
import shutil
import socket
import threading
from datetime import UTC, datetime, timedelta
from pathlib import Path
from typing import Any
from uuid import UUID, uuid4

import pytest
import uvicorn
from autplay.adapters.filesystem.deletion_ledger import FilesystemDeletionLedger
from autplay.adapters.postgresql.admin_commands import SqlAlchemyAdminCommandRepository
from autplay.adapters.postgresql.admin_users import SqlAlchemyAdminUsers
from autplay.adapters.postgresql.admin_views_runtime import SqlAlchemyAdminViewService
from autplay.adapters.postgresql.models import (
    AuditEventRow,
    DeviceRow,
    UserAccountRow,
    UserSessionRow,
)
from autplay.adapters.postgresql.models.jobs import JobRow
from autplay.adapters.postgresql.models.library import UserTrackRefRow
from autplay.adapters.postgresql.models.public_id import PublicIdRegistrationRow
from autplay.adapters.postgresql.readiness import PostgreSQLReadinessProbe
from autplay.adapters.postgresql.retained_deletion_reservations import (
    configure_retained_deletion_reservations,
)
from autplay.adapters.postgresql.web_admin_uow import SqlAlchemyWebAdminUnitOfWorkFactory
from autplay.application.admin_commands import AdminCommandService
from autplay.application.admin_deletion import AdminDeletionService
from autplay.application.web_admin import WebAdminService
from autplay.entrypoints.admin_users_http import create_admin_users_router
from autplay.entrypoints.admin_web_http import create_admin_web_router
from autplay.runtime.http import RequestRuntimeMiddleware
from autplay.runtime.metrics import RuntimeMetrics
from autplay.web.renderer import AdminTemplateRenderer
from fastapi import FastAPI
from fastapi.responses import Response
from playwright.sync_api import Browser, Page, expect, sync_playwright
from psycopg import Connection
from sqlalchemy import create_engine, select, update
from sqlalchemy.orm import Session, sessionmaker

_ROOT = Path(__file__).resolve().parents[3]
_EVIDENCE = _ROOT / "docs" / "implementation" / "evidence" / "m6-admin-web"
_SURFACES = (
    "devices",
    "sessions",
    "invitations",
    "vault",
    "jobs",
    "imports",
    "review",
    "diagnostics",
    "recovery",
    "audit",
)
_SECURITY_HEADERS = (
    "content-security-policy",
    "x-frame-options",
    "x-content-type-options",
    "referrer-policy",
    "permissions-policy",
)


def _seed_owner(connection: Connection[Any], now: datetime) -> UUID:
    row = connection.execute(
        "INSERT INTO account.user_account (display_name, role) "
        "VALUES ('M6 browser qualification owner', 'OWNER') RETURNING user_id"
    ).fetchone()
    assert row is not None
    user_id = UUID(str(row[0]))
    connection.execute(
        """
        INSERT INTO account.server_instance (
          server_instance_id, identity_epoch, identity_public_key_spki,
          identity_thumbprint_sha256, label_hint, api_origin, stream_origin,
          capability_revision, created_at, updated_at
        ) VALUES (%s, 1, %s, %s, 'M6 browser qualification',
                  'https://api.invalid', 'https://stream.invalid', 1, %s, %s)
        """,
        (uuid4(), b"s" * 65, b"t" * 32, now, now),
    )
    connection.commit()
    return user_id


def _free_loopback_port() -> int:
    # Avoid Chromium's restricted service ports when Windows assigns a low ephemeral port.
    for _ in range(100):
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            port = 49152 + uuid4().int % 16384
            try:
                sock.bind(("127.0.0.1", port))
            except OSError:
                continue
            return port
    raise RuntimeError("No browser-safe loopback port available")


def _wait_until_started(server: uvicorn.Server) -> None:
    for _ in range(100):
        if server.started:
            return
        threading.Event().wait(0.05)
    raise RuntimeError("loopback admin browser server did not start")


def _assert_semantics(page: Page, *, require_table: bool) -> None:
    assert page.locator("main").count() == 1
    assert page.locator("h1").count() == 1
    assert page.locator("nav[aria-label]").count() >= 1
    assert page.locator("a.skip-link").count() == 1
    if require_table:
        assert page.locator("table, section.empty").count() >= 1


def _screenshot(page: Page, name: str) -> str:
    _EVIDENCE.mkdir(parents=True, exist_ok=True)
    path = _EVIDENCE / name
    page.screenshot(path=str(path), full_page=True)
    return path.name


def _refresh_health(page: Page, base_url: str) -> None:
    with page.expect_response(f"{base_url}/admin/?lang=en&fragment=health") as refresh:
        page.clock.run_for(10_000)
    assert refresh.value.status == 200


def test_admin_ssr_browser_qualification_real_postgresql(
    database_connection: Connection[Any],
    database_url: str,
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """Exercise real login and each read surface across accessibility display modes."""

    now = datetime.now(UTC)
    user_id = _seed_owner(database_connection, now)
    engine = create_engine(database_url, pool_pre_ping=True)
    sessions = sessionmaker(engine, class_=Session, expire_on_commit=False)
    example_id, device_id, session_id = uuid4(), uuid4(), uuid4()
    with sessions.begin() as session:
        session.add(UserAccountRow(user_id=example_id, display_name="Browser example", role="USER"))
        session.flush()
        session.add(PublicIdRegistrationRow(user_id=example_id, public_id="nightwave"))
        session.add(
            DeviceRow(
                device_id=device_id,
                user_id=example_id,
                device_name="Pixel 9",
                platform="ANDROID",
                app_version="1",
                last_seen_at=now,
            )
        )
        session.flush()
        session.add(
            UserSessionRow(
                session_id=session_id,
                user_id=example_id,
                device_id=device_id,
                refresh_token_hash=session_id.bytes * 2,
                issued_at=now,
                expires_at=now + timedelta(days=1),
                last_rotated_at=now,
                session_mode="LEGACY",
            )
        )
    web = WebAdminService(
        SqlAlchemyWebAdminUnitOfWorkFactory(sessions),
        csrf_secret=b"m6-browser-qualification-csrf-secret-long",
    )
    invitation = web.issue_invitation(user_id, now=now)
    port = _free_loopback_port()
    base_url = f"http://127.0.0.1:{port}"
    app = FastAPI()
    metrics = RuntimeMetrics()
    metric_clock = now.timestamp() - 12 * 60
    monkeypatch.setattr("autplay.runtime.metrics.time", lambda: metric_clock)
    app.add_middleware(RequestRuntimeMiddleware, metrics=metrics)

    @app.get("/api/v1/test-traffic")
    def test_traffic(fail: bool = False) -> Response:
        threading.Event().wait(0.02)
        return Response(status_code=503 if fail else 204)

    ledger = FilesystemDeletionLedger(tmp_path / "admin.sqlite3", b"w" * 32, "m6-web")
    ledger.initialize(coverage_started_at=now - timedelta(days=2))
    configure_retained_deletion_reservations(sessions, ledger=ledger, evidence_ready=lambda: True)
    commands = AdminCommandService(SqlAlchemyAdminCommandRepository(sessions))
    renderer = AdminTemplateRenderer()
    app.include_router(
        create_admin_users_router(
            web=web,
            directory=SqlAlchemyAdminUsers(sessions),
            deletion=AdminDeletionService(sessions, ledger),
            commands=commands,
            renderer=renderer,
            origin=base_url,
        )
    )
    app.include_router(
        create_admin_web_router(
            web=web,
            views=SqlAlchemyAdminViewService(sessions, vault_root=tmp_path),
            commands=commands,
            renderer=renderer,
            origin=base_url,
            source_secret=b"m6-browser-qualification-source-secret-long",
            users_enabled=True,
            vault_low_disk_bytes=shutil.disk_usage(tmp_path).total + 1,
            readiness_check=PostgreSQLReadinessProbe(engine).check,
            metrics=metrics,
        )
    )
    server = uvicorn.Server(
        uvicorn.Config(app, host="127.0.0.1", port=port, log_level="error", access_log=False)
    )
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    _wait_until_started(server)
    screenshots: list[str] = []
    evidence: dict[str, object] = {
        "schema": "autplay.m6_admin_browser_qualification.v1",
        "loopback_only": True,
        "database": "isolated_disposable_postgresql_18_4_pgvector",
        "screenshots": screenshots,
        "surfaces": list(_SURFACES),
        "locales": ["en", "ru"],
        "viewports": ["desktop", "tablet", "mobile"],
        "checks": [],
    }
    try:
        with sync_playwright() as playwright:
            browser: Browser = playwright.chromium.launch()
            context = browser.new_context(
                viewport={"width": 1440, "height": 1000}, extra_http_headers={"Origin": base_url}
            )
            page = context.new_page()
            # Start each poll only after its PostgreSQL changes are committed.
            page.clock.install(time=now - timedelta(minutes=1))
            page.clock.pause_at(now)
            login = page.goto(f"{base_url}/admin/login")
            assert login is not None and login.status == 200
            for header in _SECURITY_HEADERS:
                assert header in login.headers
            assert page.locator("form[action='/admin/login']").count() == 1
            page.locator("#browser-invitation").fill(invitation.bearer.decode())
            page.locator("button[type='submit']").click()
            page.wait_for_url(f"{base_url}/admin/")
            assert page.url == f"{base_url}/admin/", page.locator("body").inner_text()
            _assert_semantics(page, require_table=False)
            assert page.locator("html").get_attribute("lang") == "en"
            assert page.content().find(invitation.bearer.decode()) == -1
            queue = page.locator('[data-component="component_job_queue"]')
            backup = page.locator('[data-component="component_backup"]')
            vault = page.locator('[data-component="component_vault"]')
            assert queue.get_by_text("Empty", exact=True).is_visible()
            expect(backup).to_have_count(0)
            assert page.get_by_text("No requests have been recorded in this window.").is_visible()
            assert page.request.get(f"{base_url}/api/v1/test-traffic").status == 204
            metric_clock += 5 * 60
            assert page.request.get(f"{base_url}/api/v1/test-traffic?fail=1").status == 503
            metric_clock += 7 * 60
            assert page.request.get(f"{base_url}/api/v1/test-traffic").status == 204
            oldest_created_at = now - timedelta(hours=3, minutes=15)
            queued_job, track_ref = uuid4(), uuid4()
            with sessions.begin() as session:
                session.add(
                    UserTrackRefRow(
                        user_track_ref_id=track_ref,
                        user_id=user_id,
                        raw_artist="Fixture Artist",
                        raw_title="Queue Song",
                    )
                )
                session.add(
                    JobRow(
                        job_id=queued_job,
                        job_type="music.metadata.enrich",
                        schema_version=1,
                        user_id=user_id,
                        created_at=now - timedelta(minutes=45),
                        payload={"user_track_ref_id": str(track_ref)},
                    )
                )
                session.add_all(
                    [
                        JobRow(
                            job_type="vault.ingest",
                            schema_version=1,
                            user_id=user_id,
                            state="QUEUED",
                            created_at=now,
                        ),
                        JobRow(
                            job_type="library.import",
                            schema_version=1,
                            user_id=example_id,
                            state="RETRY_WAIT",
                            created_at=oldest_created_at,
                            scheduled_at=now + timedelta(minutes=10),
                            attempt_count=2,
                            payload={"diagnostic": "private queue payload"},
                        ),
                        JobRow(
                            job_type="vault.ingest",
                            schema_version=1,
                            user_id=user_id,
                            state="COMPLETED",
                            created_at=now - timedelta(days=1),
                            completed_at=now,
                        ),
                    ]
                )
                session.add(
                    JobRow(
                        job_type="discovery.acquire",
                        schema_version=1,
                        user_id=example_id,
                        state="RETRY_WAIT",
                        resource_waiting=True,
                    )
                )
                session.add_all(
                    [
                        JobRow(
                            job_type="music.metadata.enrich",
                            schema_version=1,
                            user_id=user_id,
                        )
                        for _ in range(3)
                    ]
                )
            summary = queue.locator("summary")
            _refresh_health(page, base_url)
            expect(summary).to_have_text("Oldest jobs")
            queue_counts = queue.locator(":scope > .health-metrics dd")
            expect(queue_counts).to_have_text(["5", "1", "1"])
            jobs = queue.locator(".queue-job-list > li")
            expect(jobs.first).to_be_hidden()
            summary.click()
            expect(jobs).to_have_count(5)
            expect(jobs.first).to_contain_text("library.import")
            expect(jobs.first.locator("time").first).to_have_attribute(
                "datetime", oldest_created_at.isoformat()
            )
            expect(jobs.first.locator("dd").last).to_have_text("2")
            assert "private queue payload" not in page.content()
            with sessions.begin() as session:
                session.execute(
                    update(JobRow)
                    .where(JobRow.user_id == example_id, JobRow.job_type == "library.import")
                    .values(attempt_count=3)
                )
            _refresh_health(page, base_url)
            expect(jobs.first.locator("dd").last).to_have_text("3")
            page.clock.resume()
            expect(queue.locator("details")).to_have_attribute("open", "")
            expect(summary).to_be_focused()
            expect(backup).to_have_count(0)
            expect(vault.locator(".health-warning")).to_contain_text("below the configured reserve")
            expect(vault).to_have_attribute("data-tone", "warn")
            expect(page.locator("[data-api-errors]")).to_have_text("1")
            expect(page.locator("[data-api-p95]")).to_contain_text("ms")
            expect(page.locator(".api-chart-latency rect")).to_have_count(3)
            screenshots.append(_screenshot(page, "desktop-dashboard-en.png"))
            queue.get_by_role("link", name="View full queue").click()
            page.wait_for_url("**/admin/job-queue?lang=en")
            row = page.locator(".queue-job-list > li").filter(has_text="Queue Song")
            expect(row).to_contain_text("Enrich track metadata")
            row.get_by_role("link", name="Remove from queue").click()
            expect(page.locator("main")).to_contain_text("Fixture Artist · Queue Song")
            page.get_by_role("button", name="Remove from queue").click()
            page.wait_for_url("**/admin/job-queue?lang=en&operation=*")
            expect(page.locator("main").get_by_role("status")).to_contain_text("have stopped")
            expect(row).to_have_count(0)
            with sessions() as session:
                cancelled = session.get(JobRow, queued_job)
                assert cancelled is not None and cancelled.state == "CANCELLED"
                recorded = session.scalar(
                    select(AuditEventRow).where(AuditEventRow.target_id == queued_job)
                )
                assert recorded is not None and recorded.action == "web.waiting_job_cancelled"
            page.goto(f"{base_url}/admin/?lang=ru")
            expect(page.locator('a[href^="/admin/recovery"]')).to_have_count(0)
            screenshots.append(_screenshot(page, "desktop-dashboard-ru.png"))
            page.set_viewport_size({"width": 390, "height": 844})
            queue.get_by_text("Старейшие задачи", exact=True).click()
            assert queue.evaluate("(card) => card.offsetWidth === card.parentElement.clientWidth")
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
            screenshots.append(_screenshot(page, "mobile-dashboard-ru.png"))
            page.locator('main a[href="/admin/maintenance?lang=ru"]').click()
            expect(page.locator('[data-check="postgresql"]')).to_have_attribute("data-tone", "good")
            expect(page.locator('[data-check="disk"]')).to_have_attribute("data-tone", "warn")
            _assert_semantics(page, require_table=False)
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
            with page.expect_download() as downloading:
                page.locator("[data-maintenance-report]").click()
            report = downloading.value.path().read_text(encoding="utf-8")
            checks = json.loads(report)["checks"]
            assert checks["postgresql"]["code"] == "database_ready"
            assert checks["disk"]["code"] == "disk_low"
            assert checks["job_queue"]["counts"]["resource_wait"] == 1
            for private in (
                str(user_id),
                str(example_id),
                "private queue payload",
                "Queue Song",
                "M6 browser qualification",
                invitation.bearer.decode(),
                str(tmp_path),
            ):
                assert private not in report
            page.set_viewport_size({"width": 1440, "height": 1000})
            page.goto(f"{base_url}/admin/?lang=en")

            theme = page.get_by_role("button", name="Light theme")
            theme.click()
            assert page.locator("html").get_attribute("data-admin-theme") == "light"
            page.get_by_role("navigation").get_by_role("link", name="Users").click()
            _assert_semantics(page, require_table=True)
            assert theme.get_attribute("aria-pressed") == "true"
            page.get_by_label("Login / ID").fill("@Nightwave")
            page.get_by_role("button", name="Find account").click()
            page.wait_for_url("**/admin/users?lang=en&q=%40Nightwave*")
            page.get_by_role("link", name="@nightwave").click()
            assert page.get_by_role("heading", name="@nightwave").is_visible()
            expect(page.locator(".user-meta")).to_have_css("display", "flex")
            assert page.get_by_role("region", name="Devices").get_by_text("Pixel 9").is_visible()
            assert page.get_by_role("region", name="Sessions").get_by_text("Pixel 9").is_visible()
            assert page.get_by_text("1 / 5", exact=True).is_visible()
            screenshots.append(_screenshot(page, "desktop-user-en-light.png"))
            theme.click()
            page.goto(f"{base_url}/admin/users/{example_id}?lang=ru")
            screenshots.append(_screenshot(page, "desktop-user-ru.png"))
            page.set_viewport_size({"width": 390, "height": 844})
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
            screenshots.append(_screenshot(page, "mobile-user-ru.png"))
            page.set_viewport_size({"width": 1440, "height": 1000})
            page.goto(f"{base_url}/admin/users/{example_id}?lang=en")
            page.get_by_role("link", name="End session", exact=True).click()
            page.get_by_role("button", name="Confirm change").click()
            expect(page.get_by_role("link", name="End session", exact=True)).to_have_count(0)
            page.get_by_role("link", name="Unlink device").click()
            page.get_by_role("button", name="Confirm change").click()
            expect(page.get_by_role("link", name="Unlink device")).to_have_count(0)
            page.get_by_role("link", name="Delete account").click()
            page.locator("#confirm-label").fill("@nightwave")
            page.get_by_role("button", name="Schedule deletion").click()
            expect(page.get_by_role("link", name="Cancel deletion")).to_be_visible()
            page.get_by_role("link", name="Cancel deletion").click()
            page.get_by_role("button", name="Cancel deletion").click()
            expect(page.get_by_role("link", name="Delete account")).to_be_visible()
            page.get_by_role("link", name="Suspend account").click()
            page.get_by_role("button", name="Confirm").click()
            page.wait_for_url(f"{base_url}/admin/users/{example_id}?lang=en")
            expect(page.get_by_role("link", name="Restore access")).to_be_visible()
            screenshots.append(_screenshot(page, "desktop-suspended-account-en.png"))
            page.get_by_role("link", name="Restore access").click()
            page.get_by_role("button", name="Confirm").click()
            page.wait_for_url(f"{base_url}/admin/users/{example_id}?lang=en")
            expect(page.get_by_role("link", name="Suspend account")).to_be_visible()
            page.get_by_role("link", name="Disable account").click()
            assert page.get_by_text("@nightwave", exact=True).is_visible()
            assert page.get_by_text("Disabling also removes friendships", exact=False).is_visible()
            page.get_by_role("button", name="Confirm").click()
            page.wait_for_url(f"{base_url}/admin/users/{example_id}?lang=en")
            assert page.get_by_role("link", name="Disable account").count() == 0

            for surface in _SURFACES:
                response = page.goto(f"{base_url}/admin/{surface}?lang=en")
                assert response is not None and response.status == 200
                for header in _SECURITY_HEADERS:
                    assert header in response.headers
                _assert_semantics(page, require_table=surface not in {"vault", "recovery", "jobs"})
                if surface == "jobs":
                    assert page.locator(".job-list article").count() >= 1
                assert page.content().find(invitation.bearer.decode()) == -1
                if surface in {"vault", "jobs", "review", "diagnostics", "recovery"}:
                    screenshots.append(_screenshot(page, f"desktop-{surface}-en.png"))

            page.set_viewport_size({"width": 820, "height": 1180})
            response = page.goto(f"{base_url}/admin/devices?lang=ru")
            assert response is not None and response.status == 200
            assert page.locator("html").get_attribute("lang") == "ru"
            _assert_semantics(page, require_table=True)
            page.keyboard.press("Tab")
            assert page.evaluate("document.activeElement !== document.body")
            page.evaluate("document.body.style.zoom = '2'")
            screenshots.append(_screenshot(page, "tablet-devices-ru-200pct.png"))

            page.set_viewport_size({"width": 390, "height": 844})
            page.emulate_media(color_scheme="dark", reduced_motion="reduce")
            response = page.goto(f"{base_url}/admin/sessions?lang=ru")
            assert response is not None and response.status == 200
            _assert_semantics(page, require_table=True)
            assert page.evaluate("matchMedia('(prefers-reduced-motion: reduce)').matches")
            assert page.evaluate("matchMedia('(prefers-color-scheme: dark)').matches")
            screenshots.append(_screenshot(page, "mobile-sessions-ru-dark-reduced-motion.png"))
            browser.close()
        evidence["checks"] = [
            "real_postgresql_login",
            "all_representative_read_surfaces",
            "semantic_landmarks_headings_forms_tables",
            "en_ru_desktop_tablet_mobile",
            "keyboard_focus_200_percent_zoom_reduced_motion_light_dark",
            "security_headers_and_secret_non_leakage",
            "owner_user_directory_limits_theme_and_disable_confirmation",
            "live_vault_and_oldest_queued_job",
            "owner_maintenance_download_without_personal_data",
            "live_api_histograms_and_reversible_account_suspension",
        ]
        (_EVIDENCE / "qualification.json").write_text(
            json.dumps(evidence, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
    finally:
        server.should_exit = True
        thread.join(timeout=10)
        engine.dispose()
