"""Use the owner router and Chromium to exercise recovery policy transitions."""

import re
import threading
from collections.abc import Iterator
from contextlib import contextmanager
from uuid import UUID

import pytest
import uvicorn
from autplay.application.service_control import (
    POLICY,
    Action,
    Command,
    Overview,
    Plan,
    RecoveryReport,
    RecoveryRow,
    Result,
)
from autplay.entrypoints.service_control_http import PANEL
from autplay.runtime.web_security import DEVELOPMENT_SESSION_COOKIE
from playwright.sync_api import Page, expect, sync_playwright

from . import test_service_control_http as fixture
from .test_admin_maintenance_browser import _tab_to
from .test_backup_control_browser import _free_loopback_port, _wait_until_started

_AUTO = Result(
    operation=UUID(int=42),
    action="recover_api",
    created=fixture._NOW - 3600,
    state="done",
    automatic=True,
)
_ACTIONS: tuple[Action, ...] = ("recover_stream", "enable_stream", "disable_stream")


def _snapshot(result: Result | None, *, verified: bool) -> Overview:
    enabled = bool(result and result.action == "enable_stream")
    current = fixture._status()
    current.services["stream"] = "healthy" if result else "unhealthy"
    for action in POLICY:
        current.plans[action] = Plan(revision="f" * 64, reason="changed")
    current.plans.update(
        {
            "start_stream": Plan(revision="a" * 64, reason="changed"),
            "recover_stream": Plan(revision="b" * 64, reason="changed" if result else None),
            "enable_stream": Plan(
                revision="c" * 64, reason="changed" if enabled else None if verified else "trial"
            ),
            "disable_stream": Plan(revision="d" * 64, reason=None if enabled else "changed"),
            "disable_api": Plan(revision="e" * 64),
            "enable_admin": Plan(revision="e" * 64, reason="permit"),
            "enable_worker": Plan(revision="e" * 64, reason="trial"),
        }
    )
    report = RecoveryReport(
        observed=fixture._NOW,
        stale=False,
        rows={
            "postgres": RecoveryRow(),
            "api": RecoveryRow(
                enabled=True,
                permitted=True,
                verified=True,
                incidents=3,
                repeats=1,
                manual=1,
                manual_ok=1,
                automatic=2,
                automatic_ok=2,
                average_seconds=168,
                frequent="unhealthy",
                frequency=3,
            ),
            "admin": RecoveryRow(
                verified=True,
                incidents=1,
                manual=1,
                manual_ok=1,
                average_seconds=188,
                frequent="unhealthy",
                frequency=1,
                reason="permit",
            ),
            "worker": RecoveryRow(permitted=True, reason="trial"),
            "stream": RecoveryRow(
                enabled=enabled,
                permitted=True,
                verified=verified,
                active_since=None if verified else fixture._NOW - 180,
                cause=None if verified else "unhealthy",
                incidents=1,
                manual=int(result is not None),
                manual_ok=int(result is not None),
                average_seconds=240 if verified else None,
                frequent="unhealthy",
                frequency=1,
                reason="unstable" if result and not verified else None,
            ),
        },
    )
    return current.model_copy(
        update={"recovery": report, "recent": (result, _AUTO) if result else (_AUTO,)}
    )


@contextmanager
def _browser(
    patch: pytest.MonkeyPatch, locale: str
) -> Iterator[tuple[Page, fixture._Panel, str, threading.Event]]:
    port = _free_loopback_port()
    origin = f"http://127.0.0.1:{port}"
    patch.setattr(fixture, "_ORIGIN", origin)
    panel = fixture._panel(patch)
    last: Result | None = None
    verified = threading.Event()

    def read(operation: UUID | None = None) -> Overview:
        state = _snapshot(last, verified=verified.is_set())
        selected = next((entry for entry in state.recent if entry.operation == operation), None)
        return state.model_copy(update={"selected": selected})

    def submit(command: Command) -> Result:
        nonlocal last
        result = Result(
            operation=command.operation, action=command.action, created=fixture._NOW, state="done"
        )
        last = result
        return result

    panel.control.overview.side_effect = read
    panel.control.submit.side_effect = submit
    server = uvicorn.Server(
        uvicorn.Config(
            panel.client.app,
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
            page.context.add_cookies(
                [{"name": DEVELOPMENT_SESSION_COOKIE, "value": "session", "url": origin}]
            )
            home = f"{origin}{PANEL}?lang={locale}"
            page.goto(home)
            yield page, panel, home, verified
            browser.close()
            assert not errors
    finally:
        server.should_exit = True
        thread.join(timeout=5)
        panel.client.close()
        assert not thread.is_alive()


def _widths(page: Page) -> None:
    root = page.locator("html")
    for width in (1280, 320, 390):
        page.set_viewport_size({"width": width, "height": 844})
        assert root.evaluate("el => el.scrollWidth <= el.clientWidth"), (page.url, width)


@pytest.mark.parametrize("locale", ("ru", "en"))
def test_recovery_requires_manual_success_before_enable_and_supports_disabling(
    locale: str, monkeypatch: pytest.MonkeyPatch
) -> None:
    with _browser(monkeypatch, locale) as (page, panel, home, verified):
        expect(page.locator("html")).to_have_attribute("lang", locale)
        if locale == "ru":
            page.locator("[data-theme-toggle]").click()
        expect(page.locator("[data-recovery]")).to_be_visible()
        expect(page.locator("[data-recovery-service='stream']")).to_be_visible()
        expect(page.locator("[data-recovery-service='postgres'] a")).to_have_count(0)
        expect(page.locator("[data-service-plan='enable_admin']")).to_have_count(0)
        expect(page.locator("[data-service-plan='enable_stream']")).to_have_count(0)
        expect(page.locator("[data-service-plan='disable_stream']")).to_have_count(0)
        history = page.locator("[data-recovery-service='api'] details")
        _tab_to(page, history.locator("summary"))
        page.keyboard.press("Enter")
        expect(history.locator("dl")).to_be_visible()
        expect(history.locator("dl")).to_contain_text("2 / 2")
        expect(history.locator("dl")).to_contain_text("1 / 1")
        _widths(page)
        for count, action in enumerate(_ACTIONS):
            _tab_to(page, page.locator(f"a[data-service-plan='{action}']"))
            page.keyboard.press("Enter")
            expect(page).to_have_url(f"{home}&preview={action}")
            form = page.locator("form[data-service-command]")
            expect(form.locator("input[name=action]")).to_have_value(action)
            operation = UUID(form.locator("input[name=operation_id]").input_value())
            revision = form.locator("input[name=revision]").input_value()
            _widths(page)
            assert panel.control.submit.call_count == count
            _tab_to(page, form.get_by_role("button"))
            with page.expect_response(
                lambda response: response.request.method == "POST"
            ) as submitted:
                page.keyboard.press("Enter")
            assert submitted.value.status == 303
            expect(page).to_have_url(f"{home}&operation={operation}")
            expect(page.locator("[data-service-result]")).to_have_attribute("data-state", "done")
            assert panel.control.submit.call_count == count + 1
            expected = Command(operation=operation, action=action, revision=revision)
            panel.control.submit.assert_called_with(expected)
            panel.approvals.approve.assert_called_with(panel.web.actor, expected)
            _widths(page)
            if action == "recover_stream":
                # Command completion alone does not establish a stable service.
                expect(page.locator("[data-service-plan='enable_stream']")).to_have_count(0)
                verified.set()
                page.reload()
        expect(page.locator("[data-service-plan='disable_stream']")).to_have_count(0)
        expect(page.locator("[data-service-plan='enable_stream']")).to_be_visible()
        state: Overview = panel.control.overview()
        assert state.recovery
        stale = state.recovery.model_copy(update={"stale": True})
        with monkeypatch.context() as patch:
            patch.setattr(panel.control.overview, "side_effect", None)
            patch.setattr(
                panel.control.overview, "return_value", state.model_copy(update={"recovery": stale})
            )
            page.goto(home)
            expect(page.locator("[data-service-plan='enable_stream']")).to_have_count(0)
            expect(page.locator("[data-service-plan='recover_stream']")).to_have_count(0)
            expect(page.locator("[data-service-plan='disable_api']")).to_be_visible()
        history = page.locator(f"a[href$='operation={_AUTO.operation}']")
        _tab_to(page, history)
        page.keyboard.press("Enter")
        expect(page).to_have_url(f"{home}&operation={_AUTO.operation}")
        expect(page.locator("[data-service-result]")).to_contain_text(
            re.compile("автоматическ" if locale == "ru" else "automati", re.IGNORECASE)
        )
        _widths(page)
        assert panel.control.submit.call_count == 3
