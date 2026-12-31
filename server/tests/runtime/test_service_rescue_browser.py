"""Local browser exercise of the temporary rescue UI, with no host actions."""

import secrets
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from datetime import UTC, datetime, timedelta
from unittest.mock import Mock
from uuid import UUID

import pytest
import uvicorn
from autplay.application.service_control import Command, Control, Overview, Plan, Result
from autplay.entrypoints import service_agent
from autplay.entrypoints.service_control_http import RESCUE_PANEL
from playwright.sync_api import Page, expect, sync_playwright

from .test_admin_maintenance_browser import _tab_to
from .test_backup_control_browser import _free_loopback_port, _wait_until_started

_NOW = datetime(2026, 12, 30, 12, tzinfo=UTC)
_REVISION = "a" * 64


def _status(result: Result | None = None) -> Overview:
    healthy = result is not None and result.state == "done"
    waiting = Plan(revision=_REVISION, reason=None if healthy else "dependency")
    return Overview(
        services={
            "postgres": "healthy" if healthy else "stopped",
            "api": "stopped",
            "admin": "stopped",
            "worker": "stopped",
            "stream": "stopped",
        },
        plans={
            "start_postgres": Plan(revision=_REVISION, reason="changed" if healthy else None),
            "start_api": waiting,
            "start_admin": waiting,
            "start_worker": waiting,
            "start_stream": waiting,
        },
        jobs=0 if healthy else None,
        heartbeat="stale" if healthy else "unknown",
        recent=(result,) if result else (),
        selected=result,
    )


def _widths(page: Page) -> None:
    root = page.locator("html")
    for width in (1280, 320, 390):
        page.set_viewport_size({"width": width, "height": 844})
        assert root.evaluate("el => el.scrollWidth <= el.clientWidth"), (page.url, width)


@contextmanager
def _rescue(patch: pytest.MonkeyPatch, locale: str) -> Iterator[tuple[Page, Mock, str]]:
    port = _free_loopback_port()
    host = f"127.0.0.1:{port}"
    origin = f"http://{host}"
    patch.setattr(service_agent, "_HOST", host)
    patch.setattr(service_agent, "_ORIGIN", origin)
    control = Mock(spec=Control)
    control.overview.return_value = _status()
    code = secrets.token_urlsafe(24)
    app = service_agent.rescue_app(control, code)
    server = uvicorn.Server(
        uvicorn.Config(
            app,
            host="127.0.0.1",
            port=port,
            log_level="error",
            access_log=False,
            proxy_headers=False,
        )
    )
    thread = threading.Thread(target=server.run, daemon=True)
    thread.start()
    try:
        _wait_until_started(server)
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch()
            page = browser.new_page(viewport={"width": 390, "height": 844}, reduced_motion="reduce")
            errors: list[str] = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            path = origin + RESCUE_PANEL
            page.goto(f"{path}/login?lang={locale}")
            expect(page.locator("html")).to_have_attribute("lang", locale)
            _widths(page)
            if locale == "ru":
                page.locator("[data-theme-toggle]").click()
            entry = page.locator('input[name="code"]')
            expect(entry).to_have_attribute("type", "password")
            _tab_to(page, entry)
            page.keyboard.insert_text(code)
            page.keyboard.press("Enter")
            home = f"{path}?lang={locale}"
            expect(page).to_have_url(home)
            expect(page.locator("html")).to_have_attribute(
                "data-admin-theme", "light" if locale == "ru" else "dark"
            )
            yield page, control, home
            browser.close()
            assert not errors
    finally:
        server.should_exit = True
        thread.join(timeout=5)
        assert not thread.is_alive()


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_rescue_start_poll_and_close_session(monkeypatch: pytest.MonkeyPatch, locale: str) -> None:
    with _rescue(monkeypatch, locale) as (page, control, home):
        expect(page.locator("html")).to_have_attribute("lang", locale)
        expect(page.locator("[data-service]")).to_have_count(5)
        expect(page.locator("a[data-service-plan]")).to_have_count(1)
        _widths(page)
        blocked = _status()
        blocked.services["postgres"] = "blocked"
        blocked.plans["start_postgres"] = Plan(revision=_REVISION, reason="cluster")
        control.overview.return_value = blocked
        page.goto(home)
        expect(page.locator("a[data-service-plan]")).to_have_count(0)
        expect(page.locator('[data-service="postgres"] .health-warning')).to_be_visible()
        _widths(page)
        control.overview.return_value = _status()
        page.goto(home)
        _tab_to(page, page.locator('[data-service-plan="start_postgres"]'))
        page.keyboard.press("Enter")
        expect(page).to_have_url(home + "&preview=start_postgres")
        control.submit.assert_not_called()
        _widths(page)
        form = page.locator("form[data-service-command]")
        operation = UUID(form.locator('[name="operation_id"]').input_value())
        running = Result(
            operation=operation,
            action="start_postgres",
            state="running",
            created=int(_NOW.timestamp()),
            rescue=True,
        )
        control.submit.return_value = running
        control.overview.return_value = _status(running)
        page.clock.install(time=_NOW)
        page.clock.pause_at(_NOW + timedelta(minutes=1))
        _tab_to(page, form.get_by_role("button"))
        with page.expect_response(lambda response: response.request.method == "POST") as submitted:
            page.keyboard.press("Enter")
        assert submitted.value.status == 303
        target = f"{home}&operation={operation}"
        expect(page).to_have_url(target)
        live = page.locator("[data-service-result]")
        expect(live).to_have_attribute("data-state", "running")
        expect(live).to_have_attribute(
            "data-service-live", target.removeprefix(service_agent._ORIGIN)
        )
        expect(page.locator("[data-service-plan]")).to_have_count(0)
        _widths(page)
        control.submit.assert_called_once_with(
            Command(operation=operation, action="start_postgres", revision=_REVISION)
        )
        control.overview.return_value = _status(running.model_copy(update={"state": "done"}))
        previous = control.overview.call_count
        page.clock.fast_forward(4900)
        assert control.overview.call_count == previous
        with page.expect_response(target):
            page.clock.fast_forward(200)
        expect(live).to_have_attribute("data-state", "done")
        assert live.get_attribute("data-service-live") is None
        expect(page.locator('[data-service-plan="start_api"]')).to_be_visible()
        assert control.overview.call_args.args == (operation,)
        reads = control.overview.call_count
        page.clock.fast_forward(15_000)
        assert control.overview.call_count == reads
        control.submit.assert_called_once()
        _widths(page)
        _tab_to(page, page.locator('form[action*="/close?"] button'))
        page.keyboard.press("Enter")
        expect(page).to_have_url(f"{service_agent._ORIGIN}{RESCUE_PANEL}/login?lang={locale}")
        expect(page.get_by_role("alert")).to_be_visible()
        expect(page.locator("input[name=code]")).to_have_count(0)
        assert not any(c["name"] == "sona_rescue" for c in page.context.cookies())
        page.goto(target)
        expect(page.locator("[data-service]")).to_have_count(0)
        expect(page.get_by_role("alert")).to_be_visible()
        assert control.overview.call_count == reads
